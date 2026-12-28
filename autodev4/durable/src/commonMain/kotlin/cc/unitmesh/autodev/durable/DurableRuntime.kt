package cc.unitmesh.autodev.durable

import kotlinx.serialization.json.JsonObject

enum class ReplayPolicy { SAFE, AT_MOST_ONCE }

enum class TaskKind { MODEL_REQUEST, TOOL_CALL, COMPACTION, EXTENSION }

enum class TaskStatus { REQUESTED, RUNNING, COMPLETED, INTERRUPTED, CANCELLED }

data class TaskRecord(
    val id: String,
    val sessionId: String,
    val kind: TaskKind,
    val ownerTaskId: String? = null,
    val background: Boolean = false,
    val replay: ReplayPolicy,
    val checkpoint: JsonObject,
    val status: TaskStatus,
) {
    init { require(id.isNotBlank() && sessionId.isNotBlank()) }
}

data class MemoKey(val taskId: String, val name: String) {
    init { require(taskId.isNotBlank() && name.isNotBlank()) }
}

data class DocumentRef(val kind: String, val scope: String, val id: String) {
    init { require(kind.isNotBlank() && scope.isNotBlank() && id.isNotBlank()) }
}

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

data class ConversationSnapshot(val seq: Long, val view: JsonObject)
data class ViewDelta(val seq: Long, val ops: List<JsonObject>)

fun replayPolicyFor(effectName: String): ReplayPolicy =
    if (effectName == "READ") ReplayPolicy.SAFE else ReplayPolicy.AT_MOST_ONCE
