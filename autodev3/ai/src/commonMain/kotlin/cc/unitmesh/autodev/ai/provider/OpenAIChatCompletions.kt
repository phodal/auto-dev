package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** Uses model.baseUrl as the API root and optional request options.apiKey for bearer auth. */
class OpenAIChatCompletions(private val transport: ChatHttpTransport = platformChatTransport()) : ModelStream {
    override suspend fun stream(request: ModelRequest, emit: suspend (AssistantFrame) -> Unit): Message {
        val signal = request.signal
        val output = Completion(request.model) { frame ->
            signal.checkActive()
            try {
                emit(frame)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw ReceiverFailure(e)
            }
        }
        var failure = "Invalid chat completion request"
        try {
            return coroutineScope {
                signal.checkActive()
                val http = request.chatRequest()
                val abort = launch {
                    signal.awaitAbort()
                    this@coroutineScope.cancel()
                }
                try {
                    failure = "Chat completion transport failed"
                    transport.post(http) { status, body ->
                        if (status !in 200..299) {
                            failure = "Chat completion HTTP $status"
                            error(failure)
                        }
                        failure = "Invalid or incomplete chat completion stream"
                        output.start()
                        body.readEvents { data ->
                            signal.checkActive()
                            output.chunk(Json.parseToJsonElement(data).jsonObject)
                        }
                    }
                    signal.checkActive()
                    output.finish().also { signal.checkActive() }
                } finally {
                    abort.cancel()
                }
            }
        } catch (e: ReceiverFailure) {
            throw e.original
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (signal.aborted) return output.message(StopReason.ABORTED, "Request aborted")
            if (e is CancellationException) throw e
            // Upstream exceptions, headers and error bodies may contain credentials.
            return output.message(StopReason.ERROR, failure)
        }
    }
}

private class ReceiverFailure(val original: Exception) : Exception()

private suspend fun AbortSignal.checkActive() {
    currentCoroutineContext().ensureActive()
    if (aborted) throw CancellationException("Request aborted")
}

private class Completion(private val model: Model, private val emit: suspend (AssistantFrame) -> Unit) {
    private val initial = Message.assistant(model, emptyList())
    private val blocks = mutableListOf<JsonObject>()
    private val calls = mutableListOf<PendingCall>()
    private var textIndex = -1
    private var text = ""
    private var usage = emptyUsage()
    private var reason: StopReason? = null

    fun message(stop: StopReason = reason ?: StopReason.STOP, error: String? = null) = Message(buildJsonObject {
        initial.fields.forEach { (key, value) -> put(key, value) }
        put("content", JsonArray(blocks.toList()))
        put("usage", usage)
        put("stopReason", stop.wire)
        error?.let { put("errorMessage", it) }
    })

    suspend fun start() = emit(AssistantFrame("start", initial))

    private suspend fun frame(type: String, index: Int, fields: JsonObjectBuilder.() -> Unit = {}) {
        emit(AssistantFrame(type, message(), buildJsonObject {
            put("contentIndex", index)
            fields()
        }))
    }

    suspend fun chunk(chunk: JsonObject) {
        check(chunk["error"] == null || chunk["error"] == JsonNull)
        val choice = chunk.objects("choices").firstOrNull { (it.string("index") ?: "0") == "0" }
        val counts = chunk["usage"] as? JsonObject ?: choice?.get("usage") as? JsonObject
        if (counts != null) usage = counts.toUsage(model)
        if (choice == null) return
        val delta = choice["delta"] as? JsonObject
        val content = delta?.string("content")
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
        delta?.objects("tool_calls")?.forEach { toolDelta(it) }
        choice.string("finish_reason")?.let {
            reason = when (it) {
                "stop", "end" -> StopReason.STOP
                "length" -> StopReason.LENGTH
                "tool_calls", "function_call" -> StopReason.TOOL_USE
                else -> error("Unsuccessful finish reason")
            }
        }
    }

    private suspend fun toolDelta(delta: JsonObject) {
        val id = delta.string("id").orEmpty()
        val function = delta["function"] as? JsonObject
        val index = delta["index"]?.jsonPrimitive?.intOrNull
        val existing = when {
            index != null -> calls.find { it.index == index }
            id.isNotEmpty() -> calls.find { it.id == id }
            calls.isEmpty() -> null
            else -> calls.single() // An unindexed continuation must be unambiguous.
        }
        val call = existing ?: PendingCall(index, blocks.size).also { calls.add(it) }
        if (id.isNotEmpty()) {
            check(call.id.isEmpty() || call.id == id)
            call.id = id
        }
        function?.string("name")?.let { if (it != call.name) call.name += it }
        if (existing == null) {
            blocks.add(call.block())
            frame("toolcall_start", call.position)
        }
        val raw = function?.get("arguments")
        check(raw == null || raw == JsonNull || (raw is JsonPrimitive && raw.isString))
        val piece = function?.string("arguments").orEmpty()
        call.arguments.append(piece)
        blocks[call.position] = call.block()
        frame("toolcall_delta", call.position) { put("delta", piece) }
    }

    suspend fun finish(): Message {
        val stop = checkNotNull(reason)
        check(stop != StopReason.TOOL_USE || calls.isNotEmpty())
        val ids = mutableSetOf<String>()
        for (call in calls) {
            check(stop == StopReason.LENGTH || (call.id.isNotBlank() && call.name.isNotBlank() && ids.add(call.id)))
            blocks[call.position] = call.block(final = true)
        }
        for ((index, block) in blocks.withIndex()) {
            if (index == textIndex) frame("text_end", index) { put("content", text) }
            else frame("toolcall_end", index) { put("toolCall", block) }
        }
        return message()
    }
}

private class PendingCall(val index: Int?, val position: Int) {
    var id = ""
    var name = ""
    val arguments = StringBuilder()

    fun block(final: Boolean = false): JsonObject {
        val parsed = if (arguments.isEmpty() || (!final && arguments.last() != '}')) null else try {
            Json.parseToJsonElement(arguments.toString()) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        }
        val call = ToolCall(id, name, parsed ?: JsonObject(emptyMap()))
        if (!final || parsed != null || arguments.isBlank()) return call.fields
        return JsonObject(call.fields + ("argumentsError" to JsonPrimitive("Expected a JSON object")))
    }
}

private fun JsonObject.toUsage(model: Model): JsonObject {
    val details = get("prompt_tokens_details") as? JsonObject
    val read = details?.string("cached_tokens")?.toLongOrNull()
        ?: string("prompt_cache_hit_tokens")?.toLongOrNull() ?: string("cached_tokens")?.toLongOrNull() ?: 0L
    val write = details?.string("cache_write_tokens")?.toLongOrNull() ?: 0L
    val input = ((string("prompt_tokens")?.toLongOrNull() ?: 0L) - read - write).coerceAtLeast(0)
    val output = string("completion_tokens")?.toLongOrNull() ?: 0L
    val completion = get("completion_tokens_details") as? JsonObject
    val reasoning = completion?.string("reasoning_tokens") ?: string("reasoning_tokens")
    val tokens = mapOf("input" to input, "output" to output, "cacheRead" to read, "cacheWrite" to write)
    val rates = model.fields["cost"] as? JsonObject
    return buildJsonObject {
        for ((key, count) in tokens) put(key, count)
        reasoning?.toLongOrNull()?.let { put("reasoning", it) }
        put("totalTokens", tokens.values.sum())
        if (rates == null) put("cost", emptyUsage().getValue("cost"))
        else putJsonObject("cost") {
            var total = 0.0
            for ((key, count) in tokens) {
                val cost = count * (rates.string(key)?.toDoubleOrNull() ?: 0.0) / 1_000_000
                put(key, cost)
                total += cost
            }
            put("total", total)
        }
    }
}
