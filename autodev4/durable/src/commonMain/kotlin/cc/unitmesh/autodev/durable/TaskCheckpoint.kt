package cc.unitmesh.autodev.durable

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

// Only new parked statuses use an envelope. Legacy checkpoints are always opaque user data.
fun TaskRecord.storedCheckpoint(): JsonObject {
    val condition = wait ?: return checkpoint
    return buildJsonObject {
        put("checkpoint", checkpoint)
        when (condition) {
            is TaskWait.Children -> {
                put("policy", condition.policy.name)
                putJsonArray("children") { condition.ids.sorted().forEach { add(it) } }
            }
            is TaskWait.Sleep -> {
                condition.untilMillis?.let { put("untilMillis", it) }
                condition.signal?.let { put("signal", it) }
            }
        }
    }
}

fun restoreTask(
    id: String, sessionId: String, kind: TaskKind, ownerTaskId: String?, background: Boolean,
    replay: ReplayPolicy, checkpoint: JsonObject, status: TaskStatus,
): TaskRecord {
    val condition = when (status) {
        TaskStatus.WAITING -> TaskWait.Children(
            checkpoint.getValue("children").jsonArray.map { it.jsonPrimitive.content }.toSet(),
            JoinPolicy.valueOf(checkpoint.requiredText("policy")),
        )
        TaskStatus.SLEEPING -> TaskWait.Sleep(
            checkpoint["untilMillis"]?.jsonPrimitive?.long, checkpoint["signal"]?.jsonPrimitive?.content,
        )
        else -> null
    }
    val data = if (condition == null) checkpoint else checkpoint.getValue("checkpoint").jsonObject
    return TaskRecord(id, sessionId, kind, ownerTaskId, background, replay, data, status, condition)
}
