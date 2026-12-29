package cc.unitmesh.autodev.durable

import kotlinx.serialization.json.JsonObject

enum class ReplayPolicy { SAFE, AT_MOST_ONCE }

enum class TaskKind { MODEL_REQUEST, TOOL_CALL, COMPACTION, EXTENSION }

enum class TaskStatus {
    REQUESTED, RUNNING, WAITING, SLEEPING, COMPLETING, COMPLETED, INTERRUPTED, CANCELLED;

    val terminal: Boolean get() = this == COMPLETED || this == INTERRUPTED || this == CANCELLED
}

enum class JoinPolicy { ALL, ANY }

sealed interface TaskWait {
    data class Children(val ids: Set<String>, val policy: JoinPolicy = JoinPolicy.ALL) : TaskWait {
        init { require(ids.isNotEmpty() && ids.none { it.isBlank() }) }
    }

    data class Sleep(val untilMillis: Long? = null, val signal: String? = null) : TaskWait {
        init {
            require(untilMillis != null || signal != null)
            require(signal == null || signal.isNotBlank())
        }
    }
}

data class TaskRecord(
    val id: String,
    val sessionId: String,
    val kind: TaskKind,
    val ownerTaskId: String? = null,
    val background: Boolean = false,
    val replay: ReplayPolicy,
    val checkpoint: JsonObject,
    val status: TaskStatus,
    val wait: TaskWait? = null,
) {
    init {
        require(id.isNotBlank() && sessionId.isNotBlank())
        require(ownerTaskId == null || (ownerTaskId.isNotBlank() && ownerTaskId != id))
        require((status == TaskStatus.WAITING) == (wait is TaskWait.Children))
        require((status == TaskStatus.SLEEPING) == (wait is TaskWait.Sleep))
    }
}

data class MemoKey(val taskId: String, val name: String) {
    init { require(taskId.isNotBlank() && name.isNotBlank()) }
}

data class DocumentRef(val kind: String, val scope: String, val id: String) {
    init { require(kind.isNotBlank() && scope.isNotBlank() && id.isNotBlank()) }
}

/** A document mutation committed together with a task completion. */
data class DurableDocumentWrite(val ref: DocumentRef, val value: JsonObject?)

interface HookMemoStore {
    suspend fun get(sessionId: String, key: MemoKey): JsonObject?
    suspend fun putIfAbsent(lease: SessionLease, key: MemoKey, value: JsonObject): JsonObject
}

interface DocumentStore {
    suspend fun read(sessionId: String, ref: DocumentRef): JsonObject?
}

interface DurableTaskRunner {
    suspend fun resumeUnfinished(lease: SessionLease)
    suspend fun checkpoint(lease: SessionLease, taskId: String, checkpoint: JsonObject)
}

/**
 * Durable task coordination boundary used by hosts and gateways.
 *
 * [StoreTaskRunner] is the default storage-backed implementation. A remote queue,
 * workflow service, or deterministic test scheduler can implement this contract
 * without coupling the host to a particular database transaction model.
 */
interface DurableTaskCoordinator : DurableTaskRunner, HookMemoStore, DocumentStore {
    suspend fun enqueue(lease: SessionLease, task: TaskRecord): TaskRecord
    suspend fun claim(lease: SessionLease, taskId: String): TaskRecord?
    suspend fun park(lease: SessionLease, taskId: String, checkpoint: JsonObject, wait: TaskWait)
    suspend fun signal(lease: SessionLease, taskId: String, key: String, value: JsonObject): Boolean
    suspend fun signalValue(sessionId: String, taskId: String, key: String): JsonObject?
    suspend fun wakeDue(lease: SessionLease): List<String>
    suspend fun complete(
        lease: SessionLease,
        taskId: String,
        outcome: JsonObject,
        documents: List<DurableDocumentWrite> = emptyList(),
    )

    /**
     * Complete a task and finalize one outstanding receipt in the same atomic commit.
     *
     * Implementations that cannot guarantee that boundary must fail explicitly rather
     * than fall back to the receipt-less overload.
     */
    suspend fun complete(
        lease: SessionLease,
        taskId: String,
        outcome: JsonObject,
        documents: List<DurableDocumentWrite> = emptyList(),
        receipt: ReceiptMutation.Complete,
    ): Unit = throw UnsupportedOperationException("Coordinator does not support atomic receipt completion")
    suspend fun interrupt(lease: SessionLease, taskId: String, outcome: JsonObject): Boolean
    suspend fun cancelTree(lease: SessionLease, taskId: String, includeBackground: Boolean = false)
}

data class ConversationSnapshot(val seq: Long, val view: JsonObject, val revision: Long = seq)
data class ViewDelta(val seq: Long, val ops: List<JsonObject>, val revision: Long = seq)

fun replayPolicyFor(effectName: String): ReplayPolicy =
    if (effectName == "READ") ReplayPolicy.SAFE else ReplayPolicy.AT_MOST_ONCE
