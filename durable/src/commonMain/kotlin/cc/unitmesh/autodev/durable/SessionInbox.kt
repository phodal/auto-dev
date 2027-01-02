package cc.unitmesh.autodev.durable

import kotlinx.serialization.json.JsonObject

/** The payload is immutable. Only the current session writer may move the head or acknowledge it. */
data class InboxEntry(
    val sessionId: String,
    val requestId: String,
    val position: Long,
    val input: JsonObject,
    val dueAtMillis: Long?,
    val finished: Boolean = false,
) {
    init {
        require(sessionId.isNotBlank() && requestId.isNotBlank() && position > 0)
        require(!finished || dueAtMillis == null)
    }
}

class InboxConflict : IllegalStateException("Request id already bound to different input")

/** A null deadline keeps an unresolved request at the head without polling it. */
data class InboxUpdate(val position: Long, val dueAtMillis: Long?, val finished: Boolean) {
    init { require(position > 0 && (!finished || dueAtMillis == null)) }
}

/** Optional store capability. Admission can append commands while an execution lease is held. */
interface SessionInboxStore : DurableStore {
    suspend fun enqueue(binding: DurableBinding, requestId: String, input: JsonObject): InboxEntry
    suspend fun inboxEntry(sessionId: String, requestId: String): InboxEntry?
    /** Last committed position, or zero for an empty inbox. New admissions cannot extend a scan forever. */
    suspend fun latestInboxPosition(): Long
    /** Candidates are advisory. Re-read [dueHead] under a new lease before dispatch. */
    suspend fun dueSessions(limit: Int, afterPosition: Long = 0): List<InboxEntry>
    suspend fun dueHead(lease: SessionLease): InboxEntry?
    /** Persist a cancel request without taking the execution lease. Idempotent for the same request. */
    suspend fun signalCancel(sessionId: String, requestId: String)
    suspend fun isCancelSignaled(sessionId: String, requestId: String): Boolean
}
