package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.catalog.calculateCost
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

/** Mistral Conversations uses its native chat endpoint with typed content deltas. */
class MistralConversations(private val transport: ChatHttpTransport = platformChatTransport()) : ModelStream {
    override suspend fun stream(request: ModelRequest, emit: suspend (AssistantFrame) -> Unit) =
        stream(request, emit, simple = true, observe = null)

    internal suspend fun stream(
        request: ModelRequest,
        emit: suspend (AssistantFrame) -> Unit,
        simple: Boolean,
        observe: (suspend (JsonObject) -> Unit)?,
    ): Message {
        val timeout = request.options.string("timeoutMs")?.toLongOrNull() ?: 60_000L
        var timedOut = false
        // Cancel just the wait for headers. A long thinking stream can outlive the deadline.
        val timed = ChatHttpTransport { http, receive ->
            coroutineScope {
                val timer = launch {
                    delay(timeout)
                    timedOut = true
                    error("Mistral response header timeout")
                }
                try {
                    transport.post(http) { status, body ->
                        timer.cancelAndJoin()
                        receive(status, body)
                    }
                } finally {
                    timer.cancel()
                }
            }
        }
        val result = request.streamHttp(timed, "Mistral", { mistralRequest(simple) }, emit) {
            MistralCompletion(request, it, observe)
        }
        if (!timedOut || result.stopReason != StopReason.ERROR) return result
        val error = "Mistral response headers timed out after ${timeout}ms"
        return Message(JsonObject(result.fields + ("errorMessage" to JsonPrimitive(error))))
    }
}

private class MistralCompletion(
    private val request: ModelRequest,
    private val emit: suspend (AssistantFrame) -> Unit,
    private val observe: (suspend (JsonObject) -> Unit)?,
) : StreamingCompletion {
    private val initial = Message.assistant(request.model, emptyList())
    private val blocks = mutableListOf<JsonObject>()
    private val calls = linkedMapOf<String, ChatStreamCall>()
    private var channel: String? = null
    private var responseId: String? = null
    private var usage = emptyUsage()
    private var rawStop: String? = null
    private var reason: StopReason? = null

    private fun snapshot(stop: StopReason? = reason, error: String? = null) = Message(buildJsonObject {
        initial.fields.forEach { (key, value) -> put(key, value) }
        put("content", JsonArray(blocks.toList()))
        put("usage", usage)
        put("stopReason", stop?.wire ?: "pending")
        responseId?.let { put("responseId", it) }
        rawStop?.let { put("rawStopReason", it) }
        error?.let { put("errorMessage", it) }
    })

    override suspend fun start() = emit(AssistantFrame("start", snapshot()))
    override fun failure(reason: StopReason, error: String) = snapshot(reason, error)

    override suspend fun httpFailure(status: Int, body: Flow<ByteArray>): String? =
        request.mistralHttpError(status, body)

    private suspend fun frame(type: String, index: Int, fields: JsonObjectBuilder.() -> Unit = {}) {
        emit(AssistantFrame(type, snapshot(), buildJsonObject {
            put("contentIndex", index)
            fields()
        }))
    }

    override suspend fun chunk(chunk: JsonObject) {
        val choices = chunk.getValue("choices").jsonArray
        observe?.invoke(chunk)
        check(chunk["error"] == null || chunk["error"] == JsonNull)
        if (responseId == null) responseId = chunk.chatText("id")?.takeIf { it.isNotEmpty() }
        (chunk["usage"] as? JsonObject)?.let { usage = it.mistralUsage(request.model) }
        val choice = choices.firstOrNull()?.jsonObject ?: return
        choice.chatText("finish_reason")?.takeIf { it.isNotEmpty() }?.let { value ->
            check(reason == null && value.length <= 128 && value.none { it <= ' ' })
            rawStop = value
            reason = when (value) {
                "stop" -> StopReason.STOP
                "length", "model_length" -> StopReason.LENGTH
                "tool_calls" -> StopReason.TOOL_USE
                else -> StopReason.ERROR
            }
        }
        val delta = choice.getValue("delta").jsonObject
        when (val content = delta["content"]) {
            null, JsonNull -> Unit
            is JsonPrimitive -> append("text", requireNotNull(delta.chatText("content")))
            is JsonArray -> for (item in content) {
                if (item is JsonPrimitive && item.isString) append("text", item.content)
                else when (item.jsonObject.string("type")) {
                    "text" -> append("text", item.jsonObject.chatText("text").orEmpty())
                    "thinking" -> append("thinking", item.jsonObject.objects("thinking").joinToString("") {
                        it.chatText("text").orEmpty()
                    })
                }
            }
            else -> error("Invalid Mistral delta")
        }
        delta["tool_calls"]?.takeUnless { it == JsonNull }?.jsonArray?.forEach { tool(it.jsonObject) }
    }

    private suspend fun closeChannel() {
        val kind = channel ?: return
        channel = null
        frame("${kind}_end", blocks.lastIndex) { put("content", blocks.last().getValue(kind)) }
    }

    private suspend fun append(kind: String, raw: String) {
        val delta = raw.responsesText()
        if (delta.isEmpty()) return
        if (channel != kind) {
            closeChannel()
            channel = kind
            blocks.add(buildJsonObject { put("type", kind); put(kind, "") })
            frame("${kind}_start", blocks.lastIndex)
        }
        val text = blocks.last().string(kind).orEmpty() + delta
        blocks[blocks.lastIndex] = buildJsonObject { put("type", kind); put(kind, text) }
        frame("${kind}_delta", blocks.lastIndex) { put("delta", delta) }
    }

    private suspend fun tool(delta: JsonObject) {
        closeChannel()
        val index = delta["index"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.int?.also { require(it >= 0) }
        val id = delta.chatText("id")?.takeUnless { it.isEmpty() || it == "null" } ?: mistralCallId("toolcall:${index ?: 0}")
        val key = if (index == null) "id:$id" else "index:$index"
        val function = delta.getValue("function").jsonObject
        val name = function.chatText("name").orEmpty()
        val call = calls[key] ?: ChatStreamCall(blocks.size).also {
            it.id = id
            it.name = name
            calls[key] = it
            blocks.add(it.block)
            frame("toolcall_start", it.position)
        }
        if (name.isNotEmpty()) {
            check(call.name.isEmpty() || call.name == name)
            call.name = name
        }
        val piece = when (val value = function["arguments"]) {
            is JsonObject -> value.toString()
            else -> function.chatText("arguments").orEmpty()
        }
        call.append(piece)
        blocks[call.position] = call.block
        frame("toolcall_delta", call.position) { put("delta", piece) }
    }

    override suspend fun finish(): Message {
        closeChannel()
        val ids = mutableSetOf<String>()
        for (call in calls.values) {
            check(reason == StopReason.LENGTH || (call.name.isNotBlank() && ids.add(call.id)))
            val block = call.finish()
            blocks[call.position] = block
            frame("toolcall_end", call.position) { put("toolCall", block) }
        }
        check(reason != StopReason.TOOL_USE || calls.isNotEmpty())
        return when (reason) {
            null -> snapshot(StopReason.ERROR, "Mistral stream ended without a finish reason")
            StopReason.ERROR -> snapshot(StopReason.ERROR, "Provider stopped with: $rawStop")
            else -> snapshot()
        }
    }
}

private fun JsonObject.mistralUsage(model: Model): JsonObject {
    fun JsonObject.count(key: String) = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
    val prompt = (count("prompt_tokens") ?: 0L).coerceAtLeast(0)
    val output = (count("completion_tokens") ?: 0L).coerceAtLeast(0)
    val details = listOf("promptTokensDetails", "prompt_tokens_details", "promptTokenDetails", "prompt_token_details")
    val read = details.firstNotNullOfOrNull { name ->
        (this[name] as? JsonObject)?.let { it.count("cached_tokens") ?: it.count("cachedTokens") }
    } ?: count("numCachedTokens") ?: count("num_cached_tokens") ?: 0L
    val cached = read.coerceIn(0, prompt)
    val data = buildJsonObject {
        put("input", prompt - cached)
        put("output", output)
        put("cacheRead", cached)
        put("cacheWrite", 0)
        put("totalTokens", count("total_tokens")?.takeIf { it > 0 } ?: (prompt + output))
    }
    return JsonObject(data + ("cost" to calculateCost(model, data)))
}

// Retain only a bounded provider message. Never copy opaque proxy errors, keys or arbitrary headers into history.
private suspend fun ModelRequest.mistralHttpError(status: Int, body: Flow<ByteArray>): String? = withTimeoutOrNull(1_000) {
    val bytes = ByteArray(16_384)
    var used = 0
    body.takeWhile { chunk ->
        if (chunk.size > bytes.size - used) return@takeWhile false
        chunk.copyInto(bytes, used)
        used += chunk.size
        true
    }.collect()
    val root = Json.parseToJsonElement(bytes.decodeToString(0, used)).jsonObject
    val message = root.chatText("message")?.takeIf { it.isNotBlank() && it.length <= 4000 } ?: return@withTimeoutOrNull null
    val secrets = listOfNotNull(options.string("apiKey")) + listOf(model.fields, options).flatMap { source ->
        (source["headers"] as? JsonObject).orEmpty().values.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    }
    if (secrets.any { it.isNotBlank() && it.substringAfterLast(' ') in message }) return@withTimeoutOrNull null
    if (message.contains("Bearer ", true) || message.contains("api-key", true)) return@withTimeoutOrNull null
    val safe = buildJsonObject { put("message", message) }
    "Mistral API error ($status): $safe"
}
