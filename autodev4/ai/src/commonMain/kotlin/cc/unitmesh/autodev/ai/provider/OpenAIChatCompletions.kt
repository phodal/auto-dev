package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.serialization.json.*

/** Required wire types are checked even when a field is optional or nullable. */
internal fun JsonObject.chatText(key: String): String? {
    val value = get(key) ?: return null
    if (value == JsonNull) return null
    require(value is JsonPrimitive && value.isString)
    return value.content
}

/** Uses model.baseUrl as the API root and optional request options.apiKey for bearer auth. */
class OpenAIChatCompletions(
    private val transport: ChatHttpTransport = platformChatTransport(),
    private val onProviderStreamEvent: (suspend (JsonObject) -> Unit)? = null,
) : ModelStream {
    override suspend fun stream(request: ModelRequest, emit: suspend (AssistantFrame) -> Unit) =
        request.streamHttp(transport, "chat completion", ModelRequest::chatRequest, emit) {
            Completion(request, it, onProviderStreamEvent)
        }
}

private class Completion(
    request: ModelRequest,
    private val emit: suspend (AssistantFrame) -> Unit,
    private val onProviderStreamEvent: (suspend (JsonObject) -> Unit)?,
) : StreamingCompletion {
    private val initial = Message.assistant(request.model, emptyList())
    private val blocks = mutableListOf<JsonObject>()
    private val metadata = ChatStreamMetadata(request.model)
    private val reasoning = ChatStreamReasoning(request.model.provider)
    private val calls = ChatStreamCalls(request)
    private var thinkingIndex = -1
    private var textIndex = -1
    private var text = ""

    override fun failure(reason: StopReason, error: String): Message {
        if (thinkingIndex >= 0) blocks[thinkingIndex] = reasoning.block(final = true)
        return message(reason, error)
    }

    private fun message(stop: StopReason? = metadata.reason, error: String? = metadata.error) = Message(buildJsonObject {
        initial.fields.forEach { (key, value) -> put(key, value) }
        put("content", JsonArray(blocks.toList()))
        metadata.write(this)
        put("stopReason", stop?.wire ?: "pending")
        error?.let { put("errorMessage", it) }
    })

    override suspend fun start() = emit(AssistantFrame("start", message()))

    private suspend fun frame(type: String, index: Int, fields: JsonObjectBuilder.() -> Unit = {}) {
        emit(AssistantFrame(type, message(), buildJsonObject {
            put("contentIndex", index)
            fields()
        }))
    }

    // Some compatible endpoints send a JSON null heartbeat between actual chunk objects.
    private val heartbeat = JsonObject(emptyMap())
    override fun decode(data: String): JsonObject {
        val value = Json.parseToJsonElement(data)
        return if (value == JsonNull) heartbeat else value.jsonObject
    }

    override suspend fun chunk(chunk: JsonObject) {
        if (chunk === heartbeat) return
        onProviderStreamEvent?.invoke(chunk)
        check(chunk["error"] == null || chunk["error"] == JsonNull)
        val choice = chunk["choices"]?.jsonArray?.firstOrNull {
            (it.jsonObject.string("index") ?: "0") == "0"
        }?.jsonObject
        metadata.read(chunk, choice)
        val delta = choice?.get("delta")?.takeUnless { it == JsonNull }?.jsonObject ?: return

        // A single delta can contain reasoning, visible text and multiple calls, in that order.
        val thought = reasoning.read(delta)
        if (thinkingIndex < 0 && reasoning.present) {
            thinkingIndex = blocks.size
            blocks.add(reasoning.block())
            frame("thinking_start", thinkingIndex)
        }
        if (thought != null) {
            blocks[thinkingIndex] = reasoning.block(thought)
            frame("thinking_delta", thinkingIndex) { put("delta", thought) }
        }
        val content = delta.chatText("content")
        if (!content.isNullOrEmpty()) {
            if (textIndex < 0) {
                textIndex = blocks.size
                blocks.add(textBlock(""))
                frame("text_start", textIndex)
            }
            text += content
            blocks[textIndex] = textBlock(text)
            frame("text_delta", textIndex) { put("delta", content) }
        }
        delta["tool_calls"]?.takeUnless { it == JsonNull }?.jsonArray?.forEach {
            val (call, piece) = calls.resolve(it.jsonObject, blocks.size)
            if (call.position == blocks.size) {
                blocks.add(call.block)
                frame("toolcall_start", call.position)
            }
            val fragment = call.append(piece)
            blocks[call.position] = call.block
            frame("toolcall_delta", call.position) { put("delta", fragment) }
        }
    }

    override suspend fun finish(): Message {
        metadata.finish(calls.hasCalls, blocks.isNotEmpty(), text)
        check(metadata.reason != StopReason.TOOL_USE || calls.hasCalls)
        for (index in blocks.indices) {
            when (index) {
                thinkingIndex -> {
                    blocks[index] = reasoning.block(final = true)
                    frame("thinking_end", index) { put("content", reasoning.text) }
                }
                textIndex -> frame("text_end", index) { put("content", text) }
                else -> {
                    val call = calls[index]
                    check(metadata.reason == StopReason.LENGTH || (call.id.isNotBlank() && call.name.isNotBlank()))
                    val block = call.finish()
                    blocks[index] = block
                    call.custom?.close(null)?.let { frame("toolcall_delta", index) { put("delta", it) } }
                    frame("toolcall_end", index) { put("toolCall", block) }
                }
            }
        }
        return message()
    }
}
