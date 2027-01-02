package cc.unitmesh.autodev.host.jvm.supervisor

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.coding.session.assertValidSessionId
import cc.unitmesh.autodev.durable.*
import cc.unitmesh.autodev.durable.workflow.*
import cc.unitmesh.autodev.host.*
import cc.unitmesh.autodev.host.jvm.DurableSession
import cc.unitmesh.autodev.host.jvm.durable
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.util.UUID

@Serializable
data class SubmissionView(
    val sessionId: String,
    val requestId: String,
    val status: String,
    val attemptId: String? = null,
    val untilMillis: Long? = null,
    val answer: String? = null,
)

@Serializable
data class RequestSummary(val requestId: String, val status: String, val untilMillis: Long?, val text: String?)

/** Run in the service's own scope, independently of any HTTP request or subscriber. */
class SessionSupervisor(
    val store: SessionInboxStore,
    private val factory: HostFactory,
    private val ttlMillis: Long = DEFAULT_LEASE_TTL_MILLIS,
    private val leaseHeartbeat: Boolean = true,
) {
    init { require(ttlMillis > 0) }

    /** Administrative operation. Provisioning never silently adopts local history or changes a binding. */
    suspend fun provision(spec: SessionSpec) = withContext(Dispatchers.IO) {
        assertValidSessionId(spec.sessionId)
        val ref = managedSpec(spec.sessionId)
        val value = Json.encodeToJsonElement(spec).jsonObject
        store.readDocument(spec.sessionId, ref)?.let {
            require(it == value) { "Session configuration mismatch" }
            return@withContext
        }
        open(spec, create = true).use { session ->
            val cursor = checkNotNull(store.cursor(spec.sessionId))
            require(cursor.seq == 0L && store.listReceipts(spec.sessionId).isEmpty()) { "Session already in use" }
            store.commit(session.lease) {
                check(document(ref) == null)
                putDocument(ref, value)
            }
        }
    }

    private suspend fun spec(id: String): SessionSpec? = store.readDocument(id, managedSpec(id))?.let {
        Json.decodeFromJsonElement<SessionSpec>(it).also { spec -> check(spec.sessionId == id) }
    }

    suspend fun owns(sessionId: String, principal: String) = spec(sessionId)?.principal == principal

    /** Null masks both missing and unauthorized sessions. The client never supplies a workspace or model. */
    suspend fun submit(sessionId: String, principal: String, requestId: String, text: String): SubmissionView? {
        val spec = spec(sessionId)?.takeIf { it.principal == principal } ?: return null
        assertValidSessionId(requestId)
        require(requestId.length <= 128 && text.isNotBlank())
        val entry = store.enqueue(spec.binding.durable(), requestId, buildJsonObject { put("text", text) })
        return view(entry)
    }

    suspend fun status(sessionId: String, principal: String, requestId: String): SubmissionView? {
        if (!owns(sessionId, principal)) return null
        return store.inboxEntry(sessionId, requestId)?.let { view(it) }
    }

    private suspend fun checkpoint(entry: InboxEntry) = store.readDocument(
        entry.sessionId, DocumentRef(DurableWorkflow.KIND, entry.sessionId, entry.requestId),
    )?.let { Json.decodeFromJsonElement<Checkpoint>(it) }

    private suspend fun view(entry: InboxEntry): SubmissionView {
        val state = checkpoint(entry)
        val submitted = store.findSubmission(entry.sessionId, entry.requestId)
        val answer = if (state?.status == RunStatus.COMPLETED) {
            val archived = checkNotNull(submitted).submissionResult(entry.sessionId)
            check(archived.attempt.id == state.results.getValue(DELIVER).string("attemptId"))
            archived.messages.lastOrNull { it.role == "assistant" }?.text
        } else null
        return SubmissionView(entry.sessionId, entry.requestId, state?.status?.name ?: "QUEUED",
            submitted?.string("attemptId"), state?.untilMillis, answer)
    }

    /**
     * Cancel the observed request. A late completion cannot overwrite the terminal checkpoint.
     * An unconfirmed write stays UNKNOWN instead of being treated as a clean cancel.
     */
    suspend fun cancel(sessionId: String, principal: String, requestId: String): SubmissionView? {
        val spec = spec(sessionId)?.takeIf { it.principal == principal } ?: return null
        val entry = store.inboxEntry(sessionId, requestId) ?: return null
        val current = checkpoint(entry)
        if (current?.status?.terminal == true) return view(entry)
        store.signalCancel(sessionId, requestId)
        return try {
            withContext(Dispatchers.IO) {
                open(spec).use { session ->
                    val workflow = workflow(spec, session.lease, entry)
                    val head = store.dueHead(session.lease)
                    if (checkpoint(entry) == null && head?.requestId != entry.requestId) {
                        return@use view(entry)
                    }
                    if (checkpoint(entry) == null) {
                        workflow.start(buildJsonObject {
                            put("position", entry.position)
                            put("requestId", entry.requestId)
                            put("specVersion", spec.version)
                        })
                    }
                    if (store.hasBlockingUnconfirmedReceipt(sessionId)) workflow.abandonUnknown()
                    else workflow.cancel()
                    view(checkNotNull(store.inboxEntry(sessionId, requestId)))
                }
            }
        } catch (_: SessionLeaseHeldException) {
            view(checkNotNull(store.inboxEntry(sessionId, requestId)))
        }
    }

    /**
     * Human audit for a blocked UNKNOWN or FAILED head. This never re-executes the original work.
     * Finishing the inbox is the only way later requests become schedulable.
     */
    suspend fun reconcile(
        sessionId: String,
        principal: String,
        requestId: String,
        outcome: String,
        note: String,
    ): SubmissionView? {
        require(outcome in setOf("completed", "failed")) { "Reconcile outcome must be completed or failed" }
        val spec = spec(sessionId)?.takeIf { it.principal == principal } ?: return null
        val entry = store.inboxEntry(sessionId, requestId) ?: return null
        val state = checkpoint(entry) ?: return null
        if (state.status != RunStatus.UNKNOWN && state.status != RunStatus.FAILED) {
            throw IllegalStateException("Only UNKNOWN or FAILED heads can be reconciled")
        }
        val pending = store.listReceipts(sessionId)
        val previousAudit = store.readDocument(sessionId, receiptAuditRef(sessionId))
        return withContext(Dispatchers.IO) {
            open(spec).use { session ->
                store.commit(session.lease) {
                    putDocument(
                        DocumentRef("unknown-audit", sessionId, requestId),
                        buildJsonObject {
                            put("requestId", requestId)
                            put("outcome", outcome)
                            put("note", note)
                            put("status", state.status.name)
                        },
                    )
                    putDocument(
                        receiptAuditRef(sessionId),
                        mergeReceiptAudit(previousAudit, requestId, outcome, pending),
                    )
                    updateInbox(entry.position, finished = true)
                    retireActiveSubmission(sessionId, requestId)
                }
                view(checkNotNull(store.inboxEntry(sessionId, requestId)))
            }
        }
    }

    suspend fun audit(sessionId: String, principal: String, requestId: String): JsonObject? {
        if (!owns(sessionId, principal)) return null
        return store.readDocument(sessionId, DocumentRef("unknown-audit", sessionId, requestId))
    }

    /** Describe the original input only to its owner. Avoid loading an entire archived reply on each poll. */
    suspend fun describe(sessionId: String, principal: String, requestId: String): RequestSummary? {
        if (!owns(sessionId, principal)) return null
        val entry = store.inboxEntry(sessionId, requestId) ?: return null
        val state = checkpoint(entry)
        return RequestSummary(requestId, state?.status?.name ?: "QUEUED", state?.untilMillis,
            entry.input.string("text").takeIf { !entry.finished })
    }

    /** A gate covers this immutable request, never an arbitrary tool or a future request. */
    suspend fun decide(sessionId: String, principal: String, requestId: String, decision: Decision): Delivery? {
        val spec = spec(sessionId)?.takeIf { it.principal == principal } ?: return null
        val entry = store.inboxEntry(sessionId, requestId) ?: return null
        val state = checkpoint(entry) ?: return Delivery.CLOSED
        state.decisions[APPROVAL]?.let {
            if (it != decision) throw InboxConflict()
            return Delivery.DUPLICATE
        }
        if (state.status != RunStatus.WAITING) return Delivery.CLOSED
        return withContext(Dispatchers.IO) {
            open(spec).use { session ->
                val workflow = workflow(spec, session.lease, entry)
                workflow.decide(APPROVAL, decision)
            }
        }
    }

    /** One pass is also a deterministic entry point for embedded workers and restart tests. */
    suspend fun drainOnce(limit: Int = 32, parallelism: Int = 4): Int = coroutineScope {
        require(parallelism > 0)
        val handled = java.util.concurrent.atomic.AtomicInteger()
        val slots = Semaphore(parallelism)
        store.dueSessions(limit).map { entry ->
            async {
                slots.acquire()
                try {
                    if (dispatch(entry)) handled.incrementAndGet()
                } finally {
                    slots.release()
                }
            }
        }.awaitAll()
        handled.get()
    }

    /** A bad binding or a lost lease must not kill other sessions or starve later pages. */
    suspend fun run(
        parallelism: Int = 4,
        pollMillis: Long = 250,
        onFailure: (String?, Exception) -> Unit,
    ): Unit = supervisorScope {
        require(parallelism > 0 && pollMillis > 0)
        val slots = Semaphore(parallelism)
        var cursor = 0L
        var lastPosition = 0L
        while (isActive) {
            val available = slots.availablePermits
            // A busy poll is not the end of a page. Preserve progress past broken sessions.
            if (available == 0) {
                delay(pollMillis)
                continue
            }
            val entries = try {
                store.dueSessions(available, cursor).also { page ->
                    // Freeze the end of each non-empty pass. Even a steady stream of newer rows
                    // must leave room for a previously queued head or an expired approval.
                    if (cursor == 0L && page.isNotEmpty()) lastPosition = store.latestInboxPosition()
                }
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                onFailure(null, failure)
                delay(pollMillis)
                continue
            }
            for (entry in entries) {
                slots.acquire()
                cursor = entry.position
                launch {
                    try {
                        dispatch(entry)
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        onFailure(entry.sessionId, failure)
                    } finally {
                        slots.release()
                    }
                }
            }
            if (entries.size < available || cursor >= lastPosition) cursor = 0L
            delay(pollMillis)
        }
    }

    private fun open(spec: SessionSpec, create: Boolean = false) = DurableSession.open(
        store, spec.binding, createIfMissing = create, owner = "supervisor-${UUID.randomUUID()}", ttlMillis = ttlMillis,
        heartbeat = if (leaseHeartbeat) null else { { AutoCloseable { } } },
    )

    private suspend fun dispatch(candidate: InboxEntry): Boolean = withContext(Dispatchers.IO) {
        val spec = checkNotNull(spec(candidate.sessionId)) { "Missing session configuration" }
        val session = try { open(spec) } catch (_: SessionLeaseHeldException) { return@withContext false }
        session.use {
            val entry = store.dueHead(session.lease) ?: return@withContext false
            if (entry.position != candidate.position) return@withContext false
            val workflow = workflow(spec, session.lease, entry)
            workflow.start(buildJsonObject {
                put("position", entry.position)
                put("requestId", entry.requestId)
                put("specVersion", spec.version)
            })
            val work = workflow.claim(verifyExhausted = true) ?: return@withContext true
            deliver(session, spec, entry, workflow, work)
            true
        }
    }

    private fun workflow(spec: SessionSpec, lease: SessionLease, entry: InboxEntry) = DurableWorkflow(
        store, lease, entry.requestId, spec.plan(), onTransition = { state ->
            // A crash cannot commit the checkpoint and lose its wake, or acknowledge the next command.
            when (state.status) {
                RunStatus.WAITING -> updateInbox(entry.position, checkNotNull(state.untilMillis))
                RunStatus.UNKNOWN, RunStatus.FAILED -> updateInbox(entry.position)
                RunStatus.COMPLETED, RunStatus.CANCELLED, RunStatus.DENIED, RunStatus.TIMED_OUT -> {
                    updateInbox(entry.position, finished = true)
                    retireActiveSubmission(entry.sessionId, entry.requestId)
                }
                else -> updateInbox(entry.position, timestampMillis)
            }
        },
    )

    private suspend fun deliver(
        session: DurableSession, spec: SessionSpec, entry: InboxEntry, workflow: DurableWorkflow, work: Dispatch,
    ) {
        val id = entry.sessionId
        val request = entry.requestId
        val text = checkNotNull(entry.input.string("text"))
        val previous = store.findSubmission(id, request)
        if (store.isCancelSignaled(id, request)) {
            if (store.hasBlockingUnconfirmedReceipt(id)) workflow.unknown(work)
            else workflow.cancel()
            return
        }
        if (store.hasBlockingUnconfirmedReceipt(id)) {
            workflow.unknown(work)
            return
        }
        if (previous != null && (previous.string("text") != text || previous.string("requestId") != request)) {
            workflow.fail(work)
            return
        }
        if (previous != null && previous.string("status") != "pending") {
            settle(session, workflow, work, request, previous)
            return
        }
        if (work is Dispatch.Verify || store.readDocument(id, activeSubmission(id)) != previous) {
            workflow.fail(work)
            return
        }
        factory.resolve(spec).use { capabilities ->
            if (!session.canRecover(previous, capabilities.tools, store.auditedCallIds(id))) {
                workflow.unknown(work)
                return
            }
            val runtime = DurableRuntime(store, session.lease).forDelivery(request)
            runtime.cancelRequested = { store.isCancelSignaled(id, request) }
            val host = ExecutionHost(
                spec.binding, session.manager, capabilities.model, capabilities.stream,
                capabilities.tools, capabilities.authorizer, session.receipts,
                systemPrompt = capabilities.systemPrompt, options = capabilities.options,
                automaticCompaction = capabilities.automaticCompaction,
                durable = runtime, executionEnv = capabilities.environment,
            )
            try {
                coroutineScope {
                    val prompt = async {
                        // prompt with the original key handles both a new delivery and a pending selected branch.
                        host.prompt(text, request)
                    }
                    val watch = launch {
                        while (isActive && prompt.isActive) {
                            if (store.isCancelSignaled(id, request)) {
                                host.abortActive()
                                prompt.cancel()
                                break
                            }
                            delay(20)
                        }
                    }
                    try {
                        prompt.await()
                    } catch (cancelled: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        if (!store.isCancelSignaled(id, request)) throw cancelled
                    } finally {
                        watch.cancel()
                    }
                }
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (store.isCancelSignaled(id, request)) {
                    if (store.hasBlockingUnconfirmedReceipt(id)) workflow.unknown(work)
                    else workflow.cancel()
                    return
                }
                if (store.hasBlockingUnconfirmedReceipt(id)) {
                    workflow.unknown(work)
                    throw failure
                }
                // A model or transport crash without an unconfirmed write stays recoverable.
                // The SAFE delivery step retries under a new lease until maxAttempts is exhausted.
                throw failure
            } finally {
                host.close()
            }
        }
        if (store.isCancelSignaled(id, request)) {
            val archived = store.findSubmission(id, request)
            if (store.hasBlockingUnconfirmedReceipt(id)) workflow.unknown(work)
            else if (archived?.string("status") == "cancelled") settle(session, workflow, work, request, archived)
            else workflow.cancel()
            return
        }
        if (store.hasBlockingUnconfirmedReceipt(id)) {
            workflow.unknown(work)
            return
        }
        settle(session, workflow, work, request, checkNotNull(store.findSubmission(id, request)))
    }

    private suspend fun settle(
        session: DurableSession, workflow: DurableWorkflow, work: Dispatch, request: String, archived: JsonObject,
    ) {
        val id = session.binding.sessionId
        if (archived.string("status") !in setOf("completed", "cancelled")) {
            workflow.fail(work)
            return
        }
        val result = try {
            archived.submissionResult(id)
        } catch (_: SubmissionConflict) {
            workflow.fail(work)
            return
        }
        val attempt = result.attempt.id
        val parent = store.lookupTask(id, attempt)
        if (parent?.kind != TaskKind.EXTENSION || parent.checkpoint.string("requestId") != request ||
            parent.checkpoint.string("attempt") != attempt || archived.string("resultLeafId") != session.manager.leafId ||
            store.readDocument(id, activeSubmission(id)) != null) {
            workflow.fail(work)
            return
        }
        if (archived.string("status") == "cancelled" && result.aborted && parent.status == TaskStatus.CANCELLED) {
            workflow.cancel()
            return
        }
        val last = result.messages.lastOrNull()
        // A post-turn compaction appends one checkpoint directly after the answer. The archived
        // leaf above still has to match that exact checkpoint, even on a different JVM.
        val branch = session.manager.getBranch()
        val leaf = branch.lastOrNull()
        val answer = if (leaf?.string("type") == "compaction") branch.getOrNull(branch.lastIndex - 1) else leaf
        val selected = answer?.takeIf { it.string("type") == "message" }?.get("message")
        if (archived.string("status") != "completed" || parent.status != TaskStatus.COMPLETED || result.aborted ||
            last == null || last.fields != selected || last.role !in setOf("assistant", "toolResult") ||
            last.stopReason in setOf(StopReason.ERROR, StopReason.ABORTED)) {
            workflow.fail(work)
            return
        }
        workflow.complete(work, buildJsonObject { put("attemptId", attempt) }) {
            check(submission(request) == archived && task(attempt) == parent && document(activeSubmission(id)) == null)
            retireSupersededModels(request, attempt)
        }
    }
}

private fun DurableTransaction.retireActiveSubmission(sessionId: String, requestId: String) {
    val active = document(activeSubmission(sessionId)) ?: return
    if (active.string("requestId") == requestId) putDocument(activeSubmission(sessionId), null)
}

/** Check the signed, final arguments of interrupted effects before allowing any further model request. */
private suspend fun DurableSession.canRecover(
    previous: JsonObject?,
    tools: List<Registration>,
    auditedCalls: Set<String> = emptySet(),
): Boolean {
    val id = binding.sessionId
    val unfinished = store.unfinishedTasks(id).filter { it.kind == TaskKind.TOOL_CALL && it.replay == ReplayPolicy.AT_MOST_ONCE }
    if (previous == null) {
        // A new turn may proceed only when every leftover write belongs to an audited call.
        return unfinished.all { task -> task.id in auditedCalls && auditedReceiptPresent(task.id, auditedCalls) }
    }
    val attempt = previous.string("attemptId") ?: return false
    val messages = manager.buildSessionContext().messages.map(::Message)
    val last = messages.indexOfLast { it.role == "assistant" }
    val tail = messages.drop(last + 1)
    val answered = tail.mapNotNull { it.fields.string("toolCallId") }.toSet()
    val missing = if (last < 0 || tail.any { it.role != "toolResult" }) emptyList()
        else messages[last].calls.filterNot { it.id in answered }
    val confirmed = mutableSetOf<String>()
    for (call in missing) {
        val registration = tools.singleOrNull { it.tool.name == call.name } ?: return false
        val task = store.lookupTask(id, call.id)
        if (registration.effect == Effect.READ) {
            if (task != null && (task.replay != ReplayPolicy.SAFE || task.ownerTaskId != attempt)) return false
            continue
        }
        if (task?.kind != TaskKind.TOOL_CALL || task.ownerTaskId != attempt || task.replay != ReplayPolicy.AT_MOST_ONCE) return false
        val args = registration.tool.prepareArguments(call.arguments)
        if (task.checkpoint != args) return false
        val op = Operation(binding, OperationKey(id, STABLE_OPERATION_ATTEMPT, call.id),
            call.name, registration.version, registration.effect, args)
        if (receipts.lookup(op) !is Receipt.Completed) {
            if (call.id in auditedCalls && auditedReceiptPresent(call.id, auditedCalls)) {
                confirmed += call.id
                continue
            }
            return false
        }
        confirmed += call.id
    }
    return unfinished.all { it.id in confirmed || (it.id in auditedCalls && auditedReceiptPresent(it.id, auditedCalls)) }
}

private suspend fun DurableSession.auditedReceiptPresent(callId: String, auditedCalls: Set<String>): Boolean {
    if (callId !in auditedCalls) return false
    return store.listReceipts(binding.sessionId).any { it.callId == callId }
}
