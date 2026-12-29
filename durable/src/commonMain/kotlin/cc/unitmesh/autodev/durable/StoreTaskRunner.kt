package cc.unitmesh.autodev.durable

import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock

/** Each state change and all resulting wakes share one fenced store transaction. */
class StoreTaskRunner(
    private val store: DurableStore,
    private val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : DurableTaskCoordinator {
    /** Reconcile a previous writer before dispatching anything on the new lease. */
    override suspend fun resumeUnfinished(lease: SessionLease) = store.commit(lease) {
        val active = activeTasks()
        val abandoned = active.filter { it.status == TaskStatus.RUNNING && it.replay == ReplayPolicy.AT_MOST_ONCE }
        val cancelled = descendants(active, abandoned.map { it.id }, includeBackground = false) - abandoned.map { it.id }.toSet()
        val now = nowMillis()
        for (task in active) {
            val next = when {
                task.id in cancelled -> TaskStatus.CANCELLED
                task.status == TaskStatus.RUNNING && task.replay == ReplayPolicy.AT_MOST_ONCE -> TaskStatus.INTERRUPTED
                task.status == TaskStatus.RUNNING || task.due(now) -> TaskStatus.REQUESTED
                else -> continue
            }
            putTask(task.copy(status = next, wait = null))
        }
        settleOwners(active)
    }

    /** Reserve exactly one pending phase. The caller runs its effect outside the transaction. */
    override suspend fun claim(lease: SessionLease, taskId: String): TaskRecord? = store.commit(lease) {
        val current = task(taskId) ?: return@commit null
        if (current.status != TaskStatus.REQUESTED) return@commit null
        current.copy(status = TaskStatus.RUNNING).also(::putTask)
    }

    /** Insert a new pending phase without resurrecting an existing terminal or running task. */
    override suspend fun enqueue(lease: SessionLease, task: TaskRecord): TaskRecord = store.commit(lease) {
        require(task.status == TaskStatus.REQUESTED) { "Enqueued tasks must be REQUESTED" }
        val existing = task(task.id)
        if (existing != null) return@commit existing
        putTask(task)
        task
    }

    override suspend fun checkpoint(lease: SessionLease, taskId: String, checkpoint: JsonObject) = store.commit(lease) {
        val current = task(taskId) ?: return@commit
        if (current.status == TaskStatus.RUNNING || current.status == TaskStatus.REQUESTED) {
            putTask(current.copy(checkpoint = checkpoint, status = TaskStatus.RUNNING))
        }
    }

    /** A committed wait is a safe boundary even for a phase that must never be retried in flight. */
    override suspend fun park(lease: SessionLease, taskId: String, checkpoint: JsonObject, wait: TaskWait) = store.commit(lease) {
        val current = running(taskId)
        val next = when (wait) {
            is TaskWait.Children -> {
                val finished = wait.ids.count { id ->
                    val child = requireNotNull(task(id)) { "Unknown child task" }
                    require(child.ownerTaskId == taskId) { "Cannot join another task's child" }
                    child.status.terminal
                }
                if (wait.ready(finished)) TaskStatus.REQUESTED else TaskStatus.WAITING
            }
            is TaskWait.Sleep -> {
                val signalled = wait.signal != null && document(signalRef(taskId, wait.signal)) != null
                val due = wait.untilMillis != null && wait.untilMillis <= nowMillis()
                if (signalled || due) TaskStatus.REQUESTED else TaskStatus.SLEEPING
            }
        }
        putTask(current.copy(status = next, checkpoint = checkpoint, wait = wait.takeUnless { next == TaskStatus.REQUESTED }))
    }

    /** Signal keys identify one wake. Delivery before park is durable and the first payload wins. */
    override suspend fun signal(lease: SessionLease, taskId: String, key: String, value: JsonObject): Boolean = store.commit(lease) {
        val current = task(taskId) ?: return@commit false
        val ref = signalRef(taskId, key)
        if (current.status.terminal || current.status == TaskStatus.COMPLETING || document(ref) != null) return@commit false
        putDocument(ref, value)
        if ((current.wait as? TaskWait.Sleep)?.signal == key) {
            putTask(current.copy(status = TaskStatus.REQUESTED, wait = null))
        }
        true
    }

    override suspend fun signalValue(sessionId: String, taskId: String, key: String): JsonObject? =
        store.readDocument(sessionId, signalRef(taskId, key))

    /** Called by the host timer. Unlike recovery this never rolls back a currently executing phase. */
    override suspend fun wakeDue(lease: SessionLease): List<String> = store.commit(lease) {
        val now = nowMillis()
        activeTasks().filter { it.due(now) }.map {
            putTask(it.copy(status = TaskStatus.REQUESTED, wait = null))
            it.id
        }
    }

    override suspend fun complete(
        lease: SessionLease,
        taskId: String,
        outcome: JsonObject,
        documents: List<DurableDocumentWrite>,
    ) = finish(lease, taskId, outcome, documents, receipt = null)

    override suspend fun complete(
        lease: SessionLease,
        taskId: String,
        outcome: JsonObject,
        documents: List<DurableDocumentWrite>,
        receipt: ReceiptMutation.Complete,
    ) = finish(lease, taskId, outcome, documents, receipt)

    /** Task completion, receipt finalization and document writes share one fenced commit. */
    private suspend fun finish(
        lease: SessionLease,
        taskId: String,
        outcome: JsonObject,
        documents: List<DurableDocumentWrite>,
        receipt: ReceiptMutation.Complete?,
    ) = store.commit(lease) {
        if (receipt != null) require(receipt.callId == taskId) { "Receipt belongs to another task" }
        for (write in documents) {
            val ref = write.ref
            if (ref.kind != EXECUTION_EVIDENCE_KIND) continue
            require(ref.scope == lease.sessionId && ref.id == taskId) { "Execution evidence must belong to this session and task" }
        }
        val current = running(taskId)
        val open = activeTasks()
        if (receipt != null) completeReceipt(receipt.attemptId, receipt.callId, receipt.signature, receipt.result)
        putTask(current.copy(status = TaskStatus.COMPLETING, checkpoint = outcome))
        documents.forEach { putDocument(it.ref, it.value) }
        settleOwners(open)
    }

    /** Record an in-flight failure only when the task is still owned by this execution. */
    override suspend fun interrupt(lease: SessionLease, taskId: String, outcome: JsonObject): Boolean = store.commit(lease) {
        val current = task(taskId) ?: return@commit false
        if (current.status.terminal || current.status == TaskStatus.COMPLETING) return@commit false
        putTask(current.copy(status = TaskStatus.INTERRUPTED, checkpoint = outcome, wait = null))
        true
    }

    override suspend fun cancelTree(lease: SessionLease, taskId: String, includeBackground: Boolean) = store.commit(lease) {
        val open = activeTasks()
        val root = task(taskId)
        if (root?.background == true && !includeBackground) return@commit
        val cancelled = descendants(open, listOf(taskId), includeBackground)
        for (task in open) {
            if (task.id == taskId || task.id in cancelled) putTask(task.copy(status = TaskStatus.CANCELLED, wait = null))
        }
        settleOwners(open)
    }

    private fun DurableTransaction.running(id: String): TaskRecord = checkNotNull(task(id)).also {
        check(it.status == TaskStatus.RUNNING) { "Task is not running" }
    }

    private fun signalRef(taskId: String, key: String) = DocumentRef("task-signal", taskId, key)

    private companion object {
        const val EXECUTION_EVIDENCE_KIND = "execution-evidence"
    }

    private fun TaskRecord.due(now: Long) = (wait as? TaskWait.Sleep)?.untilMillis?.let { it <= now } == true

    private fun TaskWait.Children.ready(finished: Int) = if (policy == JoinPolicy.ALL) finished == ids.size else finished > 0

    // Walk each edge once. A detached background branch keeps its own ordinary children.
    private fun DurableTransaction.descendants(open: List<TaskRecord>, roots: List<String>, includeBackground: Boolean): Set<String> {
        // Include terminal intermediate owners so a retry can still reach their unfinished descendants.
        val indexed = mutableMapOf<String, TaskRecord>()
        val pendingOwners = ArrayDeque(open)
        while (pendingOwners.isNotEmpty()) {
            val next = pendingOwners.removeFirst()
            if (indexed.put(next.id, next) != null) continue
            next.ownerTaskId?.let { owner -> task(owner)?.let(pendingOwners::addLast) }
        }
        val children = indexed.values.filter { includeBackground || !it.background }.groupBy { it.ownerTaskId }
        val pending = ArrayDeque(roots)
        val seen = mutableSetOf<String>()
        while (pending.isNotEmpty()) {
            for (child in children[pending.removeFirst()].orEmpty()) if (seen.add(child.id)) pending.addLast(child.id)
        }
        return seen
    }

    // Finalize leaves first, then evaluate joins against the final live set, including this commit's changes.
    private fun DurableTransaction.settleOwners(open: List<TaskRecord>) {
        val live = open.associateByTo(mutableMapOf()) { it.id }
        for (task in tasks) {
            if (task.status.terminal) live.remove(task.id) else live[task.id] = task
        }
        val children = live.values.filterNot { it.background }.groupingBy { it.ownerTaskId }.eachCount().toMutableMap()
        val ready = ArrayDeque(live.values.filter { it.status == TaskStatus.COMPLETING && it.id !in children })
        while (ready.isNotEmpty()) {
            val task = ready.removeFirst()
            live.remove(task.id)
            putTask(task.copy(status = TaskStatus.COMPLETED))
            if (task.background) continue
            val owner = live[task.ownerTaskId] ?: continue
            val remaining = children.getValue(owner.id) - 1
            children[owner.id] = remaining
            if (remaining == 0 && owner.status == TaskStatus.COMPLETING) ready.addLast(owner)
        }
        for (task in live.values) {
            val join = task.wait as? TaskWait.Children ?: continue
            if (join.ready(join.ids.count { it !in live })) putTask(task.copy(status = TaskStatus.REQUESTED, wait = null))
        }
    }

    override suspend fun get(sessionId: String, key: MemoKey) = store.getMemo(sessionId, key)

    override suspend fun putIfAbsent(lease: SessionLease, key: MemoKey, value: JsonObject): JsonObject {
        store.getMemo(lease.sessionId, key)?.let { return it }
        store.commit(lease) { putMemo(key, value) }
        return store.getMemo(lease.sessionId, key) ?: value
    }

    override suspend fun read(sessionId: String, ref: DocumentRef) = store.readDocument(sessionId, ref)
}
