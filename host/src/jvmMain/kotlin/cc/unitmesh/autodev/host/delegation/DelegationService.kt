package cc.unitmesh.autodev.host.delegation

import cc.unitmesh.autodev.durable.*
import cc.unitmesh.autodev.host.jvm.startLeaseHeartbeat
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.util.UUID

@Serializable
private data class Intent(val origin: Origin, val binding: BindingRef, val prompt: String, val thread: String? = null)

@Serializable
private data class ExternalSessionSpec(val origin: Origin, val binding: BindingRef, val thread: String)

private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).toHexString()

private fun ConversationRef.document() = DocumentRef("external-session-v1", id, id)
private fun Origin.owner(id: String) = DurableBinding(principal, id, "external", workspace)

@Serializable
private data class Record(val execution: Execution, val native: NativeRun? = null)

/**
 * Use a dedicated inbox store, separate from the managed SessionSupervisor.
 * Each conversation or independent task owns one leased inbox. Only the first claim can submit.
 */
class DelegationService(
    private val store: SessionInboxStore,
    private val registry: AgentProviderRegistry,
    private val pollMillis: Long = 2_000,
) {
    init { require(pollMillis > 0) }

    suspend fun discover(origin: Origin) = registry.discover(origin)

    private suspend fun conversations(origin: Origin, binding: BindingRef) =
        registry.resolve(origin, binding, Action.OPEN) as ConversationProvider

    suspend fun threads(origin: Origin, binding: BindingRef, page: PageRequest = PageRequest()): ThreadPage {
        val result = conversations(origin, binding).threads(page)
        conversations(origin, binding)
        return result
    }

    suspend fun open(origin: Origin, binding: BindingRef, thread: String, page: PageRequest = PageRequest()): OpenConversation {
        require(thread.isNotBlank())
        val spec = ExternalSessionSpec(origin, binding, thread)
        val ref = ConversationRef("chat-" + digest(Json.encodeToString(spec)))
        val history = history(spec, page)
        if (store.readDocument(ref.id, ref.document()) == null) {
            withLease(ref.id) { lease ->
                store.bind(lease, origin.owner(ref.id), buildJsonObject { put("type", "session"); put("id", ref.id) })
                store.commit(lease) { putDocument(ref.document(), Json.encodeToJsonElement(spec).jsonObject) }
            }
        }
        conversations(origin, binding)
        return OpenConversation(ref, history)
    }

    private suspend fun session(origin: Origin, ref: ConversationRef): ExternalSessionSpec {
        val data = store.readDocument(ref.id, ref.document()) ?: throw AccessDenied()
        val spec = Json.decodeFromJsonElement<ExternalSessionSpec>(data)
        if (spec.origin != origin) throw AccessDenied()
        return spec
    }

    suspend fun history(origin: Origin, ref: ConversationRef, page: PageRequest = PageRequest()) =
        history(session(origin, ref), page)

    private suspend fun history(spec: ExternalSessionSpec, page: PageRequest): HistoryPage {
        val result = conversations(spec.origin, spec.binding).history(spec.thread, page)
        verify(result.thread.id == spec.thread)
        conversations(spec.origin, spec.binding)
        return result
    }

    suspend fun send(origin: Origin, conversation: ConversationRef, requestId: String, prompt: String): ExecutionRef {
        require(requestId.isNotBlank() && requestId.length <= 256 && prompt.isNotBlank())
        val spec = session(origin, conversation)
        registry.resolve(origin, spec.binding, Action.SEND)
        val ref = ExecutionRef("ext-" + digest(Json.encodeToString(listOf(conversation.id, requestId))), conversation)
        val intent = Intent(origin, spec.binding, prompt, spec.thread)
        store.enqueue(origin.owner(ref.sessionId), ref.id, Json.encodeToJsonElement(intent).jsonObject)
        registry.resolve(origin, spec.binding, Action.SEND)
        return ref
    }

    suspend fun submit(origin: Origin, binding: BindingRef, requestId: String, prompt: String): ExecutionRef {
        require(requestId.isNotBlank() && requestId.length <= 256 && prompt.isNotBlank())
        registry.resolve(origin, binding, Action.SUBMIT)
        val identity = Json.encodeToString(listOf(origin.principal, origin.workspace, origin.source, requestId))
        val ref = ExecutionRef("ext-" + digest(identity))
        val owner = origin.owner(ref.id)
        if (store.cursor(ref.id) == null) {
            withLease(ref.sessionId) { lease ->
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
        intent.resolve(Action.OBSERVE)
        return record.execution.copy(answer = null)
    }

    /** Refresh even when automatic observation is paused or the result was initially unavailable. */
    suspend fun refresh(origin: Origin, ref: ExecutionRef): Execution {
        val intent = intent(ref, origin)
        intent.resolve(Action.OBSERVE)
        withLease(ref.sessionId) { advance(it, ref, intent) }
        return status(origin, ref)
    }

    suspend fun result(origin: Origin, ref: ExecutionRef): Execution {
        val intent = intent(ref, origin)
        val provider = intent.resolve(Action.RESULT) as ResultReader
        val execution = withLease(ref.sessionId) { lease ->
            val record = read(ref)
            if (record.execution.state != State.COMPLETED || record.execution.answer != null) return@withLease record.execution
            val native = checkNotNull(record.native)
            intent.resolve(Action.RESULT)
            val answer = provider.result(native) ?: return@withLease record.execution
            if (answer.native != native) throw InvalidReceipt()
            intent.resolve(Action.RESULT)
            val updated = record.execution.copy(answer = answer.text)
            store.commit(lease) { putDocument(doc(ref), Json.encodeToJsonElement(record.copy(execution = updated)).jsonObject) }
            updated
        }
        intent.resolve(Action.RESULT)
        return execution
    }

    /** A second CLI process may request an interrupt owned by the live app-server process. */
    suspend fun requestCancellation(origin: Origin, ref: ExecutionRef) {
        intent(ref, origin).resolve(Action.CANCEL)
        store.signalCancel(ref.sessionId, ref.id)
    }

    suspend fun cancel(origin: Origin, ref: ExecutionRef): Execution {
        requestCancellation(origin, ref)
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
        val conversation = if (entry.sessionId == entry.requestId) null else ConversationRef(entry.sessionId)
        val ref = ExecutionRef(entry.requestId, conversation)
        try {
            withLease(ref.sessionId) { lease ->
                if (store.dueHead(lease)?.position == entry.position) advance(lease, ref, intent(ref))
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            onError(ref, e)
        }
    }

    private suspend fun advance(lease: SessionLease, ref: ExecutionRef, intent: Intent) {
        val entry = checkNotNull(store.inboxEntry(ref.sessionId, ref.id))
        // A manual refresh cannot claim a later queued turn. Only a claimed head has a document.
        val saved = stored(ref)
        if (ref.conversation != null && saved == null && store.dueHead(lease)?.position != entry.position) return
        var record = saved ?: Record(Execution(ref, State.QUEUED))
        if (record.execution.state.terminal) return
        suspend fun resolve(action: Action) = intent.resolve(action)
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
            val cancel = store.isCancelSignaled(ref.sessionId, ref.id)
            val observation = when {
                record.execution.state == State.QUEUED -> {
                    if (cancel) {
                        resolve(Action.CANCEL)
                        persist(Record(Execution(ref, State.CANCELLED, Cancellation.CONFIRMED)))
                        return
                    }
                    if (intent.thread == null) {
                        resolve(Action.SUBMIT)
                        persist(Record(Execution(ref, State.UNCONFIRMED)))
                        (resolve(Action.SUBMIT) as AgentProvider).submit(ref, intent.prompt)
                    } else {
                        val provider = resolve(Action.SEND) as ConversationProvider
                        val sent = provider.send(intent.thread, ref, intent.prompt) {
                            resolve(Action.SEND)
                            check(record.execution.state == State.QUEUED)
                            persist(Record(Execution(ref, State.UNCONFIRMED)))
                        }
                        check(record.execution.state == State.UNCONFIRMED)
                        sent
                    }
                }
                native == null -> {
                    // Launch lookup cannot prove which follow-up was accepted.
                    val recovered = if (intent.thread != null) null else
                        (resolve(Action.OBSERVE) as? SubmissionLookup)?.lookup(ref)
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
            if (intent.thread != null) verify(observation.native.thread == intent.thread)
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

    private suspend fun Intent.resolve(action: Action): AgentEndpoint {
        return if (thread == null) registry.resolve(origin, binding, action)
        else registry.resolve(origin, binding, Action.OPEN, action)
    }

    private fun doc(ref: ExecutionRef) = DocumentRef("external-execution", ref.sessionId, ref.id)

    private suspend fun read(ref: ExecutionRef) = stored(ref) ?: Record(Execution(ref, State.QUEUED))

    private suspend fun stored(ref: ExecutionRef) = store.readDocument(ref.sessionId, doc(ref))?.let {
        Json.decodeFromJsonElement<Record>(it).also { record -> check(record.execution.ref == ref) }
    }

    private suspend fun intent(ref: ExecutionRef, origin: Origin? = null): Intent {
        val entry = store.inboxEntry(ref.sessionId, ref.id) ?: throw AccessDenied()
        val intent = Json.decodeFromJsonElement<Intent>(entry.input)
        if (origin != null && origin != intent.origin) throw AccessDenied()
        return intent
    }

    private suspend fun <T> withLease(sessionId: String, block: suspend (SessionLease) -> T): T {
        val owner = UUID.randomUUID().toString()
        val lease = withTimeout(35_000) {
            var acquired: SessionLease? = null
            while (acquired == null) {
                try {
                    acquired = store.acquire(sessionId, owner)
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
