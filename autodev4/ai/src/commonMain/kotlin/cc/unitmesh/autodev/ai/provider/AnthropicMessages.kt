package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.streamjson.ToolCallArgumentsStream
import cc.unitmesh.autodev.ai.streamjson.parseToolCallArguments
import kotlinx.serialization.json.*

/** Stateless Messages API. Authentication is supplied by the host on each request. */
class AnthropicMessages(private val transport: ChatHttpTransport = platformChatTransport()) : ModelStream {
    override suspend fun stream(request: ModelRequest, emit: suspend (AssistantFrame) -> Unit) =
        stream(request, emit, simple = true, clientOwnsAuth = false, observe = null)

    internal suspend fun stream(
        request: ModelRequest,
        emit: suspend (AssistantFrame) -> Unit,
        simple: Boolean,
        clientOwnsAuth: Boolean,
        observe: (suspend (JsonObject) -> Unit)?,
    ): Message {
        val outgoing = AnthropicRequest(request, clientOwnsAuth, simple)
        return request.streamHttp(transport, "Anthropic Messages", { outgoing.http() }, emit) {
            AnthropicCompletion(request.model, outgoing.managedEffort, it, observe)
        }
    }
}

private class AnthropicCompletion(
    private val model: Model,
    private val effort: String?,
    private val emit: suspend (AssistantFrame) -> Unit,
    private val observe: (suspend (JsonObject) -> Unit)?,
) : StreamingCompletion {
    private val initial = Message.assistant(model, emptyList())
    private val blocks = mutableListOf<JsonObject>()
    private val open = mutableMapOf<Int, Slot>()
    private val seen = mutableSetOf<Int>()
    private val ignored = mutableSetOf<Int>()
    private val calls = mutableSetOf<String>()
    private val usage = AnthropicUsage(model)
    private var started = false
    private var responseId: String? = null
    private var served: String? = null
    private var transformations = emptyList<JsonObject>()
    private var rawStop: String? = null
    private var reason: StopReason? = null
    private var problem: String? = null
    override var terminal = false
        private set

    private class Slot(val index: Int, val kind: String, val arguments: ToolCallArgumentsStream? = null)

    private fun snapshot(stop: StopReason? = reason, error: String? = null) = Message(buildJsonObject {
        initial.fields.forEach { (key, value) -> put(key, value) }
        put("content", JsonArray(blocks.toList()))
        put("usage", usage.snapshot)
        put("stopReason", stop?.wire ?: "pending")
        responseId?.let { put("responseId", it) }
        served?.takeIf { it != model.id }?.let { put("responseModel", it) }
        effort?.let { put("providerThinkingLevel", it) }
        rawStop?.let { put("rawStopReason", it) }
        error?.let { put("errorMessage", it) }
        if (terminal && transformations.isNotEmpty()) putJsonArray("diagnostics") {
            addJsonObject {
                put("type", "anthropic_input_transformations")
                put("timestamp", nowMs())
                putJsonObject("details") {
                    putJsonArray("transformations") {
                        for (item in transformations) add(JsonObject(item.filterKeys { it in setOf("type", "path", "reason") }))
                    }
                }
            }
        }
    })

    override suspend fun start() = emit(AssistantFrame("start", snapshot()))

    override fun decode(data: String): JsonObject = try {
        super.decode(data)
    } catch (error: IllegalArgumentException) {
        // Some gateways leave literal control characters or invalid escapes inside partial_json.
        val repaired = parseToolCallArguments(data)
        if (repaired.argumentsError != null) throw error
        repaired.arguments
    }

    override suspend fun chunk(chunk: JsonObject) {
        val type = chunk.string("type")
        if (type == "error") error("Anthropic stream failed")
        if (type !in messageEvents) return
        observe?.invoke(chunk)
        if (type == "message_start") check(!started) else check(started)
        when (type) {
            "message_start" -> {
                val message = chunk.getValue("message").jsonObject
                started = true
                responseId = message.string("id")
                served = message.string("model")
                transformations = message.objects("input_transformations")
                usage.start(message)
            }
            "content_block_start" -> begin(chunk.getValue("index").jsonPrimitive.int, chunk.getValue("content_block").jsonObject)
            "content_block_delta" -> delta(chunk.getValue("index").jsonPrimitive.int, chunk.getValue("delta").jsonObject)
            "content_block_stop" -> end(chunk.getValue("index").jsonPrimitive.int)
            "message_delta" -> {
                if (chunk["input_transformations"] is JsonArray) transformations = chunk.objects("input_transformations")
                usage.update(chunk["usage"] as? JsonObject)
                val delta = chunk.getValue("delta").jsonObject
                delta.string("stop_reason")?.let { stop(it, delta["stop_details"] as? JsonObject) }
            }
            "message_stop" -> terminal = true
        }
    }

    private suspend fun frame(slot: Slot, phase: String, fields: JsonObjectBuilder.() -> Unit = {}) {
        emit(AssistantFrame("${slot.kind}_$phase", snapshot(), buildJsonObject {
            put("contentIndex", slot.index)
            fields()
        }))
    }

    private suspend fun begin(id: Int, block: JsonObject) {
        check(id >= 0 && seen.add(id) && reason == null)
        val index = blocks.size
        val slot = when (block.string("type")) {
            "text" -> {
                blocks.add(textBlock(block.string("text").orEmpty()))
                Slot(index, "text")
            }
            "thinking", "redacted_thinking" -> {
                val redacted = block.string("type") == "redacted_thinking"
                blocks.add(buildJsonObject {
                    put("type", "thinking")
                    if (redacted) {
                        put("thinking", "[Reasoning redacted]")
                        put("thinkingSignature", block.getValue("data"))
                        put("redacted", true)
                    } else {
                        put("thinking", block.string("thinking").orEmpty())
                        put("thinkingSignature", block.string("signature").orEmpty())
                    }
                })
                Slot(index, "thinking")
            }
            "tool_use" -> {
                val call = block.requiredString("id")
                val name = block.requiredString("name")
                check(call.isNotBlank() && calls.add(call) && name.isNotBlank())
                val input = block["input"]?.takeUnless { it == JsonNull }?.jsonObject ?: JsonObject(emptyMap())
                blocks.add(ToolCall(call, name, input).fields)
                Slot(index, "toolcall", ToolCallArgumentsStream())
            }
            "fallback" -> {
                if (blocks.isNotEmpty()) {
                    problem = "Anthropic performed an unsupported mid-output model fallback"
                    error("Unsupported fallback")
                }
                ignored.add(id)
                return
            }
            else -> {
                // Forward-compatible server blocks do not occupy a public content index.
                ignored.add(id)
                return
            }
        }
        open[id] = slot
        frame(slot, "start")
    }

    private suspend fun delta(id: Int, delta: JsonObject) {
        if (id in ignored) return
        val slot = checkNotNull(open[id])
        val block = blocks[slot.index]
        val part = when (delta.string("type")) {
            "text_delta", "thinking_delta" -> {
                check(delta.string("type") == "${slot.kind}_delta")
                val text = delta.requiredString(slot.kind)
                blocks[slot.index] = JsonObject(block + (slot.kind to JsonPrimitive(block.string(slot.kind).orEmpty() + text)))
                text
            }
            "signature_delta" -> {
                check(slot.kind == "thinking")
                val signature = block.string("thinkingSignature").orEmpty() + delta.requiredString("signature")
                blocks[slot.index] = JsonObject(block + ("thinkingSignature" to JsonPrimitive(signature)))
                return
            }
            "input_json_delta" -> {
                val raw = delta.requiredString("partial_json")
                val arguments = checkNotNull(slot.arguments).append(raw)
                blocks[slot.index] = JsonObject(block + ("arguments" to arguments))
                raw
            }
            else -> return
        }
        frame(slot, "delta") { put("delta", part) }
    }

    private suspend fun end(id: Int) {
        if (ignored.remove(id)) return
        val slot = checkNotNull(open.remove(id))
        val block = blocks[slot.index]
        val input = slot.arguments
        if (input == null) {
            frame(slot, "end") { put("content", block.getValue(slot.kind)) }
            return
        }
        if (input.text.isNotEmpty()) {
            val parsed = input.finish()
            val result = block.toMutableMap()
            result["arguments"] = parsed.arguments
            parsed.argumentsError?.let { result["argumentsError"] = JsonPrimitive(it) }
            blocks[slot.index] = JsonObject(result)
        }
        frame(slot, "end") { put("toolCall", blocks[slot.index]) }
    }

    private fun stop(raw: String, details: JsonObject?) {
        check(reason == null)
        rawStop = raw
        reason = when (raw) {
            "end_turn", "pause_turn", "stop_sequence" -> StopReason.STOP
            "tool_use" -> StopReason.TOOL_USE
            "max_tokens" -> StopReason.LENGTH
            else -> {
                problem = when (raw) {
                    "refusal" -> details?.string("explanation")?.takeIf { it.isNotBlank() }
                        ?: "The model refused to complete the request"
                    "sensitive" -> "Provider stopped with: sensitive"
                    "schema_enforcement_failed" -> "Claude's output did not match a strict schema (schema_enforcement_failed); the request can be sent again"
                    else -> "Unhandled Anthropic stop reason"
                }
                StopReason.ERROR
            }
        }
    }

    override suspend fun finish(): Message {
        if (!terminal) return snapshot(StopReason.ERROR, "Anthropic stream ended before message_stop")
        if (reason == null) return snapshot(StopReason.ERROR, "Anthropic stream ended without a stop reason")
        check(open.isEmpty())
        check(reason != StopReason.TOOL_USE || calls.isNotEmpty())
        return snapshot(reason, problem)
    }

    override fun failure(reason: StopReason, error: String) =
        snapshot(reason, if (reason == StopReason.ABORTED) error else problem ?: error)

    private companion object {
        val messageEvents = setOf(
            "message_start", "content_block_start", "content_block_delta",
            "content_block_stop", "message_delta", "message_stop"
        )
    }
}

private fun JsonObject.requiredString(key: String): String {
    val value = getValue(key).jsonPrimitive
    require(value.isString)
    return value.content
}
