package cc.unitmesh.autodev.host.delegation

import cc.unitmesh.autodev.durable.*
import cc.unitmesh.autodev.host.jvm.startLeaseHeartbeat
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.util.UUID

@Serializable
private data class Intent(val origin: Origin, val binding: BindingRef, val prompt: String)

@Serializable
private data class Record(val execution: Execution, val native: NativeRun? = null)

/**
 * Use a dedicated inbox store, separate from the managed SessionSupervisor.
 * Each execution owns one independently leased inbox. Only the first claim can submit.
 */
class DelegationService(
    private val store: SessionInboxStore,
    private val registry: AgentProviderRegistry,
    private val pollMillis: Long = 2_000,
) {
    init { require(pollMillis > 0) }

    suspend fun discover(origin: Origin) = registry.discover(origin)

    suspend fun submit(origin: Origin, binding: BindingRef, requestId: String, prompt: String): ExecutionRef {
        require(requestId.isNotBlank() && requestId.length <= 256 && prompt.isNotBlank())
        registry.resolve(origin, binding, Action.SUBMIT)
        val identity = Json.encodeToString(listOf(origin.principal, origin.workspace, origin.source, requestId))
        val ref = ExecutionRef("ext-" + MessageDigest.getInstance("SHA-256").digest(identity.encodeToByteArray()).toHexString())
        val owner = DurableBinding(origin.principal, ref.id, "external", origin.workspace)
        if (store.cursor(ref.id) == null) {
            withLease(ref) { lease ->
                store.bind(lease, owner, buildJsonObject { put("type", "session"); put("id", ref.id) })
            }
        }
        // The inbox compares the immutable payload, including the grant revision, on every retry.
        store.enqueue(owner, ref.id, Json.encodeToJsonElement(Intent(origin, binding, prompt)).jsonObject)
        registry.resolve(origin, binding, Action.SUBMIT)
        return ref
    }

    suspend fun status(origin: Origin, ref: ExecutionRef): Execution {
        val intent = intent(ref, origin)
        val record = read(ref)
        registry.resolve(origin, intent.binding, Action.OBSERVE)
        return record.execution.copy(answer = null)
    }

    /** Refresh even when automatic observation is paused or the result was initially unavailable. */
    suspend fun refresh(origin: Origin, ref: ExecutionRef): Execution {
        val intent = intent(ref, origin)
        registry.resolve(origin, intent.binding, Action.OBSERVE)
        withLease(ref) { advance(it, ref, intent) }
        return status(origin, ref)
    }

    suspend fun result(origin: Origin, ref: ExecutionRef): Execution {
        val intent = intent(ref, origin)
        val provider = registry.resolve(origin, intent.binding, Action.RESULT) as ResultReader
        val execution = withLease(ref) { lease ->
            val record = read(ref)
            if (record.execution.state != State.COMPLETED || record.execution.answer != null) return@withLease record.execution
            val native = checkNotNull(record.native)
            registry.resolve(origin, intent.binding, Action.RESULT)
            val answer = provider.result(native) ?: return@withLease record.execution
            if (answer.native != native) throw InvalidReceipt()
            registry.resolve(origin, intent.binding, Action.RESULT)
            val updated = record.execution.copy(answer = answer.text)
            store.commit(lease) { putDocument(doc(ref), Json.encodeToJsonElement(record.copy(execution = updated)).jsonObject) }
            updated
        }
        registry.resolve(origin, intent.binding, Action.RESULT)
        return execution
    }

    suspend fun cancel(origin: Origin, ref: ExecutionRef): Execution {
        val intent = intent(ref, origin)
        registry.resolve(origin, intent.binding, Action.CANCEL)
        store.signalCancel(ref.id, ref.id)
        return refresh(origin, ref)
    }

    /** Run in a service scope, independently of the parent session and UI subscribers. */
    suspend fun run(parallelism: Int = 4, onError: (ExecutionRef, Exception) -> Unit) = coroutineScope {
        require(parallelism > 0)
        while (isActive) {
            val candidates = store.dueSessions(parallelism)
            candidates.map { async { dispatch(it, onError) } }.awaitAll()
            if (candidates.size < parallelism) delay(minOf(pollMillis, 250))
        }
    }

    /** Failed exchanges retain the durable intent. A later owner only observes or looks it up. */
    suspend fun drainOnce(limit: Int = 32, onError: (ExecutionRef, Exception) -> Unit): Int {
        val candidates = store.dueSessions(limit)
        for (entry in candidates) dispatch(entry, onError)
        return candidates.size
    }

    private suspend fun dispatch(entry: InboxEntry, onError: (ExecutionRef, Exception) -> Unit) {
        val ref = ExecutionRef(entry.sessionId)
        try {
            withLease(ref) { lease ->
                if (store.dueHead(lease)?.position == entry.position) advance(lease, ref, intent(ref))
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            onError(ref, e)
        }
    }

    private suspend fun advance(lease: SessionLease, ref: ExecutionRef, intent: Intent) {
        val entry = checkNotNull(store.inboxEntry(ref.id, ref.id))
        var record = read(ref)
        if (record.execution.state.terminal) return
        suspend fun resolve(action: Action) = registry.resolve(intent.origin, intent.binding, action)
        suspend fun persist(value: Record, paused: Boolean = false) {
            store.commit(lease) {
                putDocument(doc(ref), Json.encodeToJsonElement(value).jsonObject)
                val done = value.execution.state.terminal
                updateInbox(entry.position, if (done || paused) null else timestampMillis + pollMillis, done)
            }
            record = value
        }
        try {
            val native = record.native
            val cancel = store.isCancelSignaled(ref.id, ref.id)
            val observation = when {
                record.execution.state == State.QUEUED -> {
                    if (cancel) {
                        resolve(Action.CANCEL)
                        persist(Record(Execution(ref, State.CANCELLED, Cancellation.CONFIRMED)))
                        return
                    }
                    resolve(Action.SUBMIT)
                    persist(Record(Execution(ref, State.UNCONFIRMED)))
                    resolve(Action.SUBMIT).submit(ref, intent.prompt)
                }
                native == null -> {
                    val recovered = (resolve(Action.OBSERVE) as? SubmissionLookup)?.lookup(ref)
                    if (recovered == null) {
                        persist(record, paused = true)
                        return
                    }
                    recovered
                }
                cancel && record.execution.cancellation == Cancellation.NONE -> {
                    (resolve(Action.CANCEL) as ExactCancellation).cancel(native) {
                        resolve(Action.CANCEL)
                        check(record.execution.cancellation == Cancellation.NONE)
                        persist(record.copy(execution = record.execution.copy(cancellation = Cancellation.PENDING)))
                    }
                }
                else -> resolve(Action.OBSERVE).observe(native)
            }
            if (observation.native.target != intent.binding.target || (native != null && observation.native != native)) {
                throw InvalidReceipt()
            }
            val state = observation.state
            val cancellation = when {
                record.execution.cancellation != Cancellation.PENDING -> record.execution.cancellation
                state == State.CANCELLED -> Cancellation.CONFIRMED
                state.terminal -> Cancellation.REJECTED
                else -> Cancellation.PENDING
            }
            // Keep a verified receipt even if access changed in flight. No caller can read it without a fresh grant.
            persist(Record(Execution(ref, state, cancellation), observation.native), paused = state == State.UNCONFIRMED)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            persist(record, paused = error is AccessDenied || error is InvalidReceipt)
            throw error
        }
    }

    private fun doc(ref: ExecutionRef) = DocumentRef("external-execution", ref.id, ref.id)

    private suspend fun read(ref: ExecutionRef) = store.readDocument(ref.id, doc(ref))?.let {
        Json.decodeFromJsonElement<Record>(it).also { record -> check(record.execution.ref == ref) }
    } ?: Record(Execution(ref, State.QUEUED))

    private suspend fun intent(ref: ExecutionRef, origin: Origin? = null): Intent {
        val entry = store.inboxEntry(ref.id, ref.id) ?: throw AccessDenied()
        val intent = Json.decodeFromJsonElement<Intent>(entry.input)
        if (origin != null && origin != intent.origin) throw AccessDenied()
        return intent
    }

    private suspend fun <T> withLease(ref: ExecutionRef, block: suspend (SessionLease) -> T): T {
        val owner = UUID.randomUUID().toString()
        val lease = withTimeout(35_000) {
            var acquired: SessionLease? = null
            while (acquired == null) {
                try {
                    acquired = store.acquire(ref.id, owner)
                } catch (_: SessionLeaseHeldException) {
                    delay(20)
                }
            }
            acquired
        }
        try {
            return coroutineScope {
                val job = coroutineContext.job
                startLeaseHeartbeat(lease, DEFAULT_LEASE_TTL_MILLIS) { job.cancel() }.use { block(lease) }
            }
        } finally {
            withContext(NonCancellable) { lease.release() }
        }
    }
}
