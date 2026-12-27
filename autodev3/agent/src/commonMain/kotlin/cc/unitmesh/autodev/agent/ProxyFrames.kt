package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.streamjson.ToolCallArgumentsStream
import kotlinx.serialization.json.*
import kotlin.math.roundToLong
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

internal class ProxyProtocolError(message: String) : Exception(message)

/** Restore stripped assistant frames without putting mutable parser buffers on the transcript. */
internal class ProxyFrames(model: Model, private val redact: (String) -> String) {
    private val clock = TimeSource.Monotonic.markNow()
    private val initial = Message.assistant(model, emptyList())
    private val blocks = mutableListOf<JsonObject>()
    private val open = mutableSetOf<Int>()
    private val arguments = mutableMapOf<Int, ToolCallArgumentsStream>()
    private val completedCalls = mutableSetOf<String>()
    var terminal: Message? = null
        private set

    private fun snapshot(
        reason: StopReason? = null,
        usage: JsonObject? = null,
        providerLevel: String? = null,
        detail: String? = null,
    ) = Message(buildJsonObject {
        initial.fields.forEach { (key, value) -> put(key, value) }
        put("content", JsonArray(blocks.toList()))
        put("stopReason", reason?.wire ?: "pending")
        usage?.let { put("usage", it) }
        providerLevel?.let { put("providerThinkingLevel", it) }
        detail?.let { put("errorMessage", it) }
        if (reason != null) {
            put("durationMs", clock.elapsedNow().toDouble(DurationUnit.MILLISECONDS).roundToLong().coerceAtLeast(0L))
        }
    })

    fun failure(reason: StopReason, message: String) = snapshot(reason, detail = message)

    fun accept(wire: JsonObject): AssistantFrame? {
        check(terminal == null)
        val type = wire.requiredString("type")
        when (type) {
            "start" -> return AssistantFrame(type, snapshot())
            "done", "error" -> {
                val name = wire.requiredString("reason")
                val reason = StopReason.entries.first { it.wire == name }
                val failed = reason == StopReason.ERROR || reason == StopReason.ABORTED
                require(failed == (type == "error"))
                if (!failed && reason != StopReason.LENGTH) {
                    // A preview is not executable, even if the peer sends a successful terminal frame.
                    if (arguments.isNotEmpty()) throw ProxyProtocolError("Proxy completed with an unfinished tool call")
                    require(reason != StopReason.TOOL_USE || completedCalls.isNotEmpty())
                }
                terminal = snapshot(
                    reason, wire["usage"] as? JsonObject, wire.string("providerThinkingLevel"),
                    if (failed) wire.string("errorMessage")?.let(redact) else null,
                )
                return null
            }
            "text_start", "text_delta", "text_end", "thinking_start", "thinking_delta", "thinking_end",
            "toolcall_start", "toolcall_delta", "toolcall_end" -> return content(type, wire)
            else -> return null // Ignore future, unrecognized informational events.
        }
    }

    private fun content(type: String, wire: JsonObject): AssistantFrame {
        val key = wire.getValue("contentIndex").jsonPrimitive
        require(!key.isString)
        val index = key.int
        val kind = if (type.startsWith("toolcall_")) "toolCall" else type.substringBefore('_')
        val fields = buildJsonObject {
            put("contentIndex", index)
            if (type.endsWith("_start")) {
                // Pi addresses blocks by their position in the partial message, never an arbitrary sparse ID.
                require(index == blocks.size)
                open.add(index)
                blocks += if (kind == "toolCall") {
                    arguments[index] = ToolCallArgumentsStream()
                    ToolCall(wire.requiredString("id"), wire.requiredString("toolName"), JsonObject(emptyMap())).fields
                } else buildJsonObject { put("type", kind); put(kind, "") }
                return@buildJsonObject
            }
            val block = blocks.getOrNull(index)
            if (index !in open || block?.string("type") != kind) {
                throw ProxyProtocolError("Received $type for non-$kind content")
            }
            if (type.endsWith("_delta")) {
                val delta = wire.requiredString("delta")
                put("delta", delta)
                blocks[index] = if (kind == "toolCall") {
                    JsonObject(block + ("arguments" to arguments.getValue(index).append(delta)))
                } else JsonObject(block + (kind to JsonPrimitive(block.string(kind).orEmpty() + delta)))
            } else {
                open.remove(index)
                if (kind == "toolCall") {
                    val call = finishCall(block, wire.getValue("toolCall").jsonObject)
                    arguments.remove(index)
                    blocks[index] = call
                    put("toolCall", call)
                } else {
                    wire.string("contentSignature")?.let {
                        blocks[index] = JsonObject(block + ("${kind}Signature" to JsonPrimitive(it)))
                    }
                    put("content", block.getValue(kind))
                }
            }
        }
        return AssistantFrame(type, snapshot(), fields)
    }

    private fun finishCall(start: JsonObject, call: JsonObject): JsonObject {
        val id = call.requiredString("id")
        val name = call.requiredString("name")
        require(call.string("type") == "toolCall" && call["arguments"] is JsonObject)
        require(id.isNotBlank() && name.isNotBlank() && completedCalls.add(id))
        require(start.string("id").isNullOrEmpty() || start.string("id") == id)
        // Some providers stream only a prefix of the tool name at start.
        require(name.startsWith(start.string("name").orEmpty()))
        // The server owns the finalized arguments, including replacements, errors and provider metadata.
        return JsonObject((start + call) - "partialJson")
    }
}

private fun JsonObject.requiredString(key: String): String {
    val value = getValue(key).jsonPrimitive
    require(value.isString)
    return value.content
}
