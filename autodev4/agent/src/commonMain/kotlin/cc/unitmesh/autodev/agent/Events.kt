package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.ToolCall
import kotlinx.serialization.json.*

private fun JsonObjectBuilder.call(type: String, call: ToolCall) {
    put("type", type)
    put("toolCallId", call.id)
    put("toolName", call.name)
    put("args", call.fields["arguments"] ?: JsonNull)
}

private fun List<Message>.json() = JsonArray(map { it.fields })

/** Pi event vocabulary for JSONL and host adapters. Consumers must treat transcript contents as private. */
fun AgentEvent.toJson(): JsonObject = buildJsonObject {
    (this@toJson as? AgentEvent.ToolEvent)?.parentToolCallId?.let { put("parentToolCallId", it) }
    when (val event = this@toJson) {
        AgentEvent.AgentStart -> put("type", "agent_start")
        AgentEvent.TurnStart -> put("type", "turn_start")
        is AgentEvent.MessageStart -> {
            put("type", "message_start")
            put("message", event.message.fields)
        }
        is AgentEvent.MessageUpdate -> {
            put("type", "message_update")
            put("message", event.frame.partial.fields)
            putJsonObject("assistantMessageEvent") {
                event.frame.fields.forEach { (key, field) -> put(key, field) }
                put("type", event.frame.type)
                put("partial", event.frame.partial.fields)
            }
        }
        is AgentEvent.MessageEnd -> {
            put("type", "message_end")
            put("message", event.message.fields)
        }
        is AgentEvent.ToolStart -> call("tool_execution_start", event.call)
        is AgentEvent.ToolUpdate -> {
            call("tool_execution_update", event.call)
            put("partialResult", event.partial.fields)
        }
        is AgentEvent.ToolEnd -> with(event.outcome) {
            put("type", "tool_execution_end")
            put("toolCallId", call.id)
            put("toolName", call.name)
            put("result", result.fields)
            put("isError", isError)
            durationMs?.let { put("durationMs", it) }
        }
        is AgentEvent.TurnEnd -> {
            put("type", "turn_end")
            put("message", event.message.fields)
            put("toolResults", event.toolResults.json())
        }
        is AgentEvent.AgentEnd -> {
            put("type", "agent_end")
            put("messages", event.messages.json())
        }
    }
}
