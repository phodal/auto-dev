package cc.unitmesh.autodev.durable

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Clock

/** In-memory DurableStore used by common tests and as the semantic reference for SQLite. */
class MemoryDurableStore(
    private val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : SessionInboxStore {
    internal class Session {
        var binding: DurableBinding? = null
        var header: JsonObject? = null
        var leafId: String? = null
        var seq: Long = 0
        var fencingToken: Long = 0
        var leaseOwner: String? = null
        var leaseExpiresAt: Long = 0
        var leaseTtl: Long = 0
        // The journal is append-only, so a row's seq is always its 1-based index.
        val entries = mutableListOf<JsonObject>()
        val ids = mutableSetOf<String>()
        val receipts = mutableMapOf<Pair<String, String>, DurableReceipt>()
        val tasks = mutableMapOf<String, TaskRecord>()
        val memos = mutableMapOf<MemoKey, JsonObject>()
        val documents = mutableMapOf<DocumentRef, JsonObject>()
        val submissions = mutableMapOf<String, JsonObject>()
        val inbox = linkedMapOf<String, InboxEntry>()
        val cancels = mutableSetOf<String>()
        fun head() = inbox.values.firstOrNull { !it.finished }
    }

    private inner class Lease(
        override val sessionId: String,
        override val owner: String,
        override val token: FencingToken,
        expiresAtMillis: Long,
    ) : SessionLease {
        override var expiresAtMillis: Long = expiresAtMillis
            private set
        private var released = false

        override suspend fun renew(): Boolean = mutex.withLock {
            val session = sessions[sessionId] ?: return@withLock false
            if (released || !session.holds(owner, token, nowMillis())) return@withLock false
            session.leaseExpiresAt = nowMillis() + session.leaseTtl
            expiresAtMillis = session.leaseExpiresAt
            true
        }

        override suspend fun release() = mutex.withLock {
            val session = sessions[sessionId] ?: return@withLock
            if (!released && session.leaseOwner == owner && session.fencingToken == token.value) {
                session.leaseOwner = null
                session.leaseExpiresAt = 0
            }
            released = true
        }
    }

    private val mutex = Mutex()
    private val sessions = mutableMapOf<String, Session>()
    private var closed = false
    private var position = 0L

    override suspend fun enqueue(binding: DurableBinding, requestId: String, input: JsonObject) = mutex.withLock {
        check(!closed) { "Durable store is closed" }
        val session = checkNotNull(sessions[binding.sessionId])
        require(session.binding == binding) { "Session binding mismatch" }
        session.inbox[requestId]?.also { if (it.input != input) throw InboxConflict() }
            ?: InboxEntry(binding.sessionId, requestId, ++position, input, nowMillis()).also {
                session.inbox[requestId] = it
                session.seq++
            }
    }

    override suspend fun inboxEntry(sessionId: String, requestId: String) = mutex.withLock {
        check(!closed) { "Durable store is closed" }
        sessions[sessionId]?.inbox?.get(requestId)
    }

    override suspend fun latestInboxPosition() = mutex.withLock {
        check(!closed) { "Durable store is closed" }
        position
    }

    override suspend fun dueSessions(limit: Int, afterPosition: Long) = mutex.withLock {
        check(!closed) { "Durable store is closed" }
        require(limit > 0 && afterPosition >= 0)
        val now = nowMillis()
        sessions.values.filter { it.leaseOwner == null || it.leaseExpiresAt <= now }.mapNotNull { it.head() }
            .filter { it.position > afterPosition && it.dueAtMillis != null && it.dueAtMillis <= now }
            .sortedBy { it.position }.take(limit)
    }

    override suspend fun dueHead(lease: SessionLease) = mutex.withLock {
        writable(lease).head()?.takeIf { it.dueAtMillis != null && it.dueAtMillis <= nowMillis() }
    }

    override suspend fun signalCancel(sessionId: String, requestId: String) = mutex.withLock {
        check(!closed) { "Durable store is closed" }
        require(sessionId.isNotBlank() && requestId.isNotBlank())
        val session = checkNotNull(sessions[sessionId]) { "Session not found" }
        session.cancels += requestId
    }

    override suspend fun isCancelSignaled(sessionId: String, requestId: String) = mutex.withLock {
        check(!closed) { "Durable store is closed" }
        sessions[sessionId]?.cancels?.contains(requestId) == true
    }

    override suspend fun acquire(sessionId: String, owner: String, ttlMillis: Long): SessionLease = mutex.withLock {
        check(!closed) { "Durable store is closed" }
        require(sessionId.isNotBlank() && owner.isNotBlank() && ttlMillis > 0)
        val session = sessions.getOrPut(sessionId) { Session() }
        val now = nowMillis()
        val held = session.leaseOwner != null && session.leaseExpiresAt > now
        if (held && session.leaseOwner != owner) throw SessionLeaseHeldException()
        session.fencingToken += 1
        session.leaseOwner = owner
        session.leaseTtl = ttlMillis
        session.leaseExpiresAt = now + ttlMillis
        Lease(sessionId, owner, FencingToken(session.fencingToken), session.leaseExpiresAt)
    }

    override suspend fun bind(lease: SessionLease, binding: DurableBinding, header: JsonObject) = mutex.withLock {
        val session = writable(lease)
        require(binding.sessionId == lease.sessionId) { "Session does not belong to the bound execution target" }
        validateJournal(binding.sessionId, header, emptyList())
        val existing = session.binding
        if (existing == null) {
            session.binding = binding
            session.header = header
        } else {
            require(existing == binding && session.header == header) {
                "Session belongs to a different principal or execution target"
            }
        }
    }

    override suspend fun cursor(sessionId: String): SessionCursor? = mutex.withLock {
        check(!closed) { "Durable store is closed" }
        val session = sessions[sessionId] ?: return@withLock null
        if (session.binding == null || session.header == null) return@withLock null
        SessionCursor(session.seq, session.leafId, session.entries.size.toLong())
    }

    override suspend fun load(sessionId: String): DurableSnapshot? = mutex.withLock {
        check(!closed) { "Durable store is closed" }
        val session = sessions[sessionId] ?: return@withLock null
        val binding = session.binding ?: return@withLock null
        DurableSnapshot(
            binding, checkNotNull(session.header), session.entries.toList(), session.leafId, session.seq,
            session.entries.size.toLong(),
        )
    }

    override suspend fun readEntries(sessionId: String, fromSeq: Long): List<StoredEntry> = mutex.withLock {
        check(!closed) { "Durable store is closed" }
        val session = sessions[sessionId] ?: return@withLock emptyList()
        session.entries.mapIndexedNotNull { index, entry ->
            val seq = index + 1L
            if (seq > fromSeq) StoredEntry(seq, entry) else null
        }
    }

    override suspend fun lookupReceipt(sessionId: String, attemptId: String, callId: String): DurableReceipt? =
        mutex.withLock {
            check(!closed) { "Durable store is closed" }
            sessions[sessionId]?.receipts[attemptId to callId]
        }

    override suspend fun claimReceipt(lease: SessionLease, receipt: DurableReceipt): DurableReceipt? = mutex.withLock {
        val session = writable(lease)
        checkNotNull(session.binding) { "Session is not bound" }
        require(receipt.result == null) { "Unknown receipts cannot carry a result" }
        val key = receipt.attemptId to receipt.callId
        val existing = session.receipts[key]
        if (existing == null) session.receipts[key] = receipt.copy(result = null)
        existing
    }

    override suspend fun <T> commit(lease: SessionLease, block: DurableTransaction.() -> T): T = mutex.withLock {
        val session = writable(lease)
        checkNotNull(session.binding) { "Session is not bound" }
        val transaction = DurableTransaction(nowMillis())
        val value = transaction.collect(
            lease.sessionId, session.tasks::get, { session.activeTasks() }, session.documents::get,
            session.submissions::get, block,
        )
        apply(session, lease.sessionId, transaction)
        value
    }

    override fun close() {
        closed = true
    }

    private fun writable(lease: SessionLease): Session {
        check(!closed) { "Durable store is closed" }
        val session = checkNotNull(sessions[lease.sessionId]) { "Session not found" }
        check(session.holds(lease.owner, lease.token, nowMillis())) { "Stale fencing token" }
        return session
    }

    private fun apply(session: Session, sessionId: String, transaction: DurableTransaction) {
        val head = transaction.inboxUpdate?.let { update ->
            checkNotNull(session.head()).also { check(it.position == update.position) { "Stale inbox head" } }
                .copy(dueAtMillis = update.dueAtMillis, finished = update.finished)
        }
        val nextIds = session.ids.toMutableSet()
        val nextEntries = session.entries.toMutableList()
        for (entry in transaction.entries) {
            nextIds.add(validateJournalEntry(sessionId, entry, nextIds::contains))
            nextEntries.add(entry)
        }
        val nextReceipts = session.receipts.toMutableMap()
        for (mutation in transaction.receipts) applyReceipt(nextReceipts, mutation)
        val nextLeaf = if (transaction.selected) transaction.leafId else session.leafId
        if (transaction.selected && nextLeaf != null) {
            require(nextLeaf in nextIds) { "Invalid session parent" }
        }
        if (head != null) session.inbox[head.requestId] = head
        session.ids.clear()
        session.ids.addAll(nextIds)
        session.entries.clear()
        session.entries.addAll(nextEntries)
        session.receipts.clear()
        session.receipts.putAll(nextReceipts)
        session.leafId = nextLeaf
        for (task in transaction.tasks) session.tasks[task.id] = task
        for ((key, value) in transaction.memos) if (key !in session.memos) session.memos[key] = value
        for ((ref, value) in transaction.documents) {
            if (value == null) session.documents.remove(ref) else session.documents[ref] = value
        }
        for ((requestId, submission) in transaction.submissions) {
            session.submissions[requestId] = submission
        }
        if (head != null || transaction.entries.isNotEmpty() || transaction.selected || transaction.receipts.isNotEmpty() ||
            transaction.tasks.isNotEmpty() || transaction.memos.isNotEmpty() ||
            transaction.documents.isNotEmpty() || transaction.submissions.isNotEmpty()
        ) {
            session.seq += 1
        }
    }

    private fun Session.activeTasks() = tasks.values.filterNot { it.status.terminal }

    override suspend fun lookupTask(sessionId: String, taskId: String): TaskRecord? = mutex.withLock {
        check(!closed) { "Durable store is closed" }
        sessions[sessionId]?.tasks?.get(taskId)
    }

    override suspend fun unfinishedTasks(sessionId: String): List<TaskRecord> = mutex.withLock {
        check(!closed) { "Durable store is closed" }
        sessions[sessionId]?.activeTasks().orEmpty()
    }

    override suspend fun findSubmission(sessionId: String, requestId: String): JsonObject? = mutex.withLock {
        sessions[sessionId]?.submissions[requestId]
    }

    override suspend fun requestIdForAttempt(sessionId: String, attemptId: String): String? = mutex.withLock {
        sessions[sessionId]?.submissions?.entries?.singleOrNull { it.value["attemptId"] == JsonPrimitive(attemptId) }?.key
    }

    override suspend fun getMemo(sessionId: String, key: MemoKey): JsonObject? = mutex.withLock {
        sessions[sessionId]?.memos[key]
    }

    override suspend fun readDocument(sessionId: String, ref: DocumentRef): JsonObject? = mutex.withLock {
        sessions[sessionId]?.documents[ref]
    }

    override suspend fun listReceipts(sessionId: String): List<DurableReceipt> = mutex.withLock {
        sessions[sessionId]?.receipts?.values?.toList().orEmpty()
    }
}

private fun MemoryDurableStore.Session.holds(owner: String, token: FencingToken, now: Long): Boolean =
    leaseOwner == owner && fencingToken == token.value && leaseExpiresAt > now

internal fun applyReceipt(
    receipts: MutableMap<Pair<String, String>, DurableReceipt>,
    mutation: ReceiptMutation,
) {
    when (mutation) {
        is ReceiptMutation.PutUnknown -> {
            val key = mutation.receipt.attemptId to mutation.receipt.callId
            val existing = receipts[key]
            if (existing == null) receipts[key] = mutation.receipt.copy(result = null)
            else require(existing.signature == mutation.receipt.signature) {
                "Operation id was already used with different arguments or execution scope"
            }
        }
        is ReceiptMutation.Complete -> {
            val key = mutation.attemptId to mutation.callId
            val existing = checkNotNull(receipts[key]) { "No matching outstanding operation" }
            check(existing.signature == mutation.signature && existing.result == null) {
                "No matching outstanding operation"
            }
            receipts[key] = existing.copy(result = mutation.result)
        }
        is ReceiptMutation.Release -> {
            val key = mutation.attemptId to mutation.callId
            val existing = checkNotNull(receipts[key]) { "No matching outstanding operation" }
            check(existing.signature == mutation.signature && existing.result == null) {
                "No matching outstanding operation"
            }
            receipts.remove(key)
        }
    }
}
