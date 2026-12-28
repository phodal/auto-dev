package cc.unitmesh.autodev.durable

import kotlinx.serialization.json.JsonObject

/** Monotonic ownership generation. Stores reject writes that carry a stale token. */
@kotlin.jvm.JvmInline
value class FencingToken(val value: Long) {
    init { require(value > 0) { "Fencing token must be positive" } }
}

data class DurableBinding(
    val principal: String,
    val sessionId: String,
    val target: String,
    val workspace: String,
) {
    init { require(listOf(principal, sessionId, target, workspace).all { it.isNotBlank() }) }
}

data class DurableReceipt(
    val attemptId: String,
    val callId: String,
    val signature: String,
    val intent: JsonObject,
    val result: JsonObject? = null,
) {
    init { require(attemptId.isNotBlank() && callId.isNotBlank() && signature.isNotBlank()) }
}

data class DurableSnapshot(
    val binding: DurableBinding,
    val header: JsonObject,
    val entries: List<JsonObject>,
    val leafId: String?,
    val seq: Long,
    val journalSeq: Long = 0,
)

data class StoredEntry(val seq: Long, val entry: JsonObject)

/** Session revision without journal payloads. Watchers use this for idle selection polls. */
data class SessionCursor(
    val seq: Long,
    val leafId: String?,
    val journalSeq: Long,
)

/**
 * Single-writer ownership of one session. [token] increases on every successful acquire.
 * A writer that lost the lease cannot commit, even if it still holds this object.
 */
interface SessionLease {
    val sessionId: String
    val owner: String
    val token: FencingToken
    val expiresAtMillis: Long
    suspend fun renew(): Boolean
    suspend fun release()
}

interface LeaseManager {
    suspend fun acquire(sessionId: String, owner: String, ttlMillis: Long = DEFAULT_LEASE_TTL_MILLIS): SessionLease
}

/**
 * Mutations collected for one atomic commit. The store applies every change or none of them.
 */
class DurableTransaction constructor() {
    val entries = mutableListOf<JsonObject>()
    var selected: Boolean = false
        internal set
    var leafId: String? = null
        internal set
    val receipts = mutableListOf<ReceiptMutation>()

    fun appendEntry(entry: JsonObject) {
        entries += entry
    }

    fun select(leafId: String?) {
        selected = true
        this.leafId = leafId
    }

    fun putUnknownReceipt(receipt: DurableReceipt) {
        require(receipt.result == null) { "Unknown receipts cannot carry a result" }
        receipts += ReceiptMutation.PutUnknown(receipt)
    }

    fun completeReceipt(attemptId: String, callId: String, signature: String, result: JsonObject) {
        receipts += ReceiptMutation.Complete(attemptId, callId, signature, result)
    }

    fun releaseReceipt(attemptId: String, callId: String, signature: String) {
        receipts += ReceiptMutation.Release(attemptId, callId, signature)
    }

    fun putTask(task: TaskRecord) {
        tasks += task
    }

    fun putMemo(key: MemoKey, value: JsonObject) {
        memos += key to value
    }

    fun putDocument(ref: DocumentRef, value: JsonObject?) {
        documents += ref to value
    }

    fun recordSubmission(requestId: String, submission: JsonObject) {
        submissions += requestId to submission
    }

    val tasks = mutableListOf<TaskRecord>()
    val memos = mutableListOf<Pair<MemoKey, JsonObject>>()
    val documents = mutableListOf<Pair<DocumentRef, JsonObject?>>()
    val submissions = mutableListOf<Pair<String, JsonObject>>()
}

sealed interface ReceiptMutation {
    data class PutUnknown(val receipt: DurableReceipt) : ReceiptMutation
    data class Complete(
        val attemptId: String, val callId: String, val signature: String, val result: JsonObject,
    ) : ReceiptMutation
    data class Release(val attemptId: String, val callId: String, val signature: String) : ReceiptMutation
}

/**
 * Platform-neutral durable session storage. Binding, journal, selection, and receipts
 * share one commit so a crash cannot leave a partial boundary write.
 */
interface DurableStore : LeaseManager, AutoCloseable {
    suspend fun bind(lease: SessionLease, binding: DurableBinding, header: JsonObject)
    suspend fun load(sessionId: String): DurableSnapshot?
    /** Current revision and selected leaf. Does not deserialize journal payloads. */
    suspend fun cursor(sessionId: String): SessionCursor?
    /** Journal rows with seq greater than [fromSeq]. Callers can keep only the active working set. */
    suspend fun readEntries(sessionId: String, fromSeq: Long = 0): List<StoredEntry>
    suspend fun lookupReceipt(sessionId: String, attemptId: String, callId: String): DurableReceipt?
    /**
     * Atomically reserve a missing receipt and return the previous record.
     * A null return means this caller created the Unknown reservation.
     */
    suspend fun claimReceipt(lease: SessionLease, receipt: DurableReceipt): DurableReceipt?
    suspend fun <T> commit(lease: SessionLease, block: DurableTransaction.() -> T): T
    suspend fun unfinishedTasks(sessionId: String): List<TaskRecord>
    suspend fun findSubmission(sessionId: String, requestId: String): JsonObject?
    suspend fun getMemo(sessionId: String, key: MemoKey): JsonObject?
    suspend fun readDocument(sessionId: String, ref: DocumentRef): JsonObject?
    suspend fun listReceipts(sessionId: String): List<DurableReceipt>
}

const val DEFAULT_LEASE_TTL_MILLIS: Long = 30_000
