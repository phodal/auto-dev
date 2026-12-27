package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.AgentEvent
import cc.unitmesh.autodev.agent.toJson
import cc.unitmesh.autodev.ai.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * JSON/RPC stdout projection. Streaming updates drop cumulative snapshots.
 * Usage, tool-call ids, and tool names stay because their size is constant.
 */
fun toJsonEvent(event: JsonObject): JsonObject {
    if (event.string("type") != "message_update") return event
    val message = event["message"] as? JsonObject
    if (message?.string("role") != "assistant") {
        error("message_update message is not an assistant message")
    }
    val assistant = event["assistantMessageEvent"] as? JsonObject
        ?: error("message_update is missing assistantMessageEvent")
    return buildJsonObject {
        put("type", JsonPrimitive("message_update"))
        message["usage"]?.let { put("usage", it) }
        put("assistantMessageEvent", jsonAssistantMessageEvent(assistant))
    }
}

fun toJsonEvent(event: AgentEvent): JsonObject = toJsonEvent(event.toJson())

private fun jsonAssistantMessageEvent(event: JsonObject): JsonObject {
    if (event.string("type") == "toolcall_start") {
        val toolCall = toolCallAt(event)
        return buildJsonObject {
            event.forEach { (key, value) -> if (key != "partial") put(key, value) }
            toolCall["id"]?.let { put("id", it) }
            toolCall["name"]?.let { put("toolName", it) }
        }
    }
    if ("partial" !in event) return event
    return JsonObject(event.filterKeys { it != "partial" })
}

private fun JsonPrimitive.contentIndex(): Int? {
    intOrNull?.let { return it }
    val value = doubleOrNull ?: return null
    if (value % 1.0 != 0.0 || value < Int.MIN_VALUE.toDouble() || value > Int.MAX_VALUE.toDouble()) return null
    return value.toInt()
}

private fun toolCallAt(event: JsonObject): JsonObject {
    val primitive = event["contentIndex"] as? JsonPrimitive
    val index = primitive?.contentIndex()
    val indexLabel = index?.toString() ?: primitive?.content ?: "undefined"
    val partial = event["partial"] as? JsonObject
    val content = partial?.get("content") as? JsonArray
    val toolCall = if (content != null && index != null) content.getOrNull(index) as? JsonObject else null
    if (toolCall?.string("type") != "toolCall") {
        error("toolcall_start content at index $indexLabel is not a tool call")
    }
    return toolCall
}
