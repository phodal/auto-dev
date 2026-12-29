package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.streamjson.ToolCallArgumentsStream
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.*

/** Pi gateways accept the transcript directly, including system and tool changes. */
class PiMessages(private val transport: ChatHttpTransport = platformChatTransport()) : ModelStream {
    override suspend fun stream(request: ModelRequest, emit: suspend (AssistantFrame) -> Unit) =
        stream(request, emit, observe = null)

    internal suspend fun stream(
        request: ModelRequest,
        emit: suspend (AssistantFrame) -> Unit,
        observe: (suspend (JsonObject) -> Unit)?,
    ): Message = request.streamHttp(transport, "pi-messages", { piRequest() }, emit) {
        PiCompletion(request, it, observe)
    }
}

private fun ModelRequest.piRequest(): ChatHttpRequest {
    require(model.api == "pi-messages")
    val key = options.requiredString("apiKey")
    require(key.isNotBlank())
    val base = model.fields.requiredString("baseUrl").trimEnd('/')
    require(base.startsWith("https://") || base.startsWith("http://"))
    val authority = base.substringAfter("://").substringBefore('/')
    require(authority.isNotEmpty() && '@' !in authority && base.none { it <= ' ' || it in "?#\\" })
    val url = "$base/messages" + if (options.enabled("debug")) "?debug=1" else ""
    val headers = buildMap {
        put("authorization", "Bearer $key")
        put("accept", "text/event-stream")
        put("content-type", "application/json")
        for ((name, value) in (options["headers"] as? JsonObject).orEmpty()) {
            if (value == JsonNull) remove(name.lowercase()) else put(name.lowercase(), value.jsonPrimitive.content)
        }
        require(all { (name, value) ->
            name.isNotBlank() && name.none { it <= ' ' || it == ':' } && value.none { it < ' ' || it == '\u007f' }
        })
    }
    val body = buildJsonObject {
        put("model", model.id)
        putJsonObject("context") { put("messages", JsonArray(messages.map { it.fields })) }
        putJsonObject("options") {
            for (name in listOf("temperature", "maxTokens", "toolChoice")) options[name]?.let { put(name, it) }
            (sessionId ?: options.string("sessionId"))?.let { put("sessionId", it) }
            (options.string("reasoning") ?: thinkingLevel.takeUnless { it == "off" })?.let { put("reasoning", it) }
            val retention = options.string("cacheRetention")
                ?: (options["env"] as? JsonObject)?.string("PI_CACHE_RETENTION")?.takeIf { it == "long" }
            retention?.let { put("cacheRetention", it) }
        }
    }
    return ChatHttpRequest(url, headers, body.toString())
}

private class PiCompletion(
    private val request: ModelRequest,
    private val emit: suspend (AssistantFrame) -> Unit,
    private val observe: (suspend (JsonObject) -> Unit)?,
) : StreamingCompletion {
    private val initial = Message.assistant(request.model, emptyList())
    private val blocks = mutableListOf<JsonObject>()
    private val open = mutableMapOf<Int, ToolCallArgumentsStream?>()
    private val calls = mutableSetOf<String>()
    private val skipped = JsonObject(emptyMap())
    private var problem: String? = null
    private var result: Message? = null
    override val terminal get() = result != null

    // Pi has its own start event. A gateway may also send a terminal event alone.
    override suspend fun start() = Unit

    override fun decode(data: String): JsonObject = when (data.trim()) {
        "", "null" -> skipped
        else -> super.decode(data)
    }

    override suspend fun chunk(chunk: JsonObject) {
        if (chunk === skipped) return
        observe?.invoke(chunk)
        val type = chunk.requiredString("type")
        when (type) {
            "done", "error" -> {
                val wire = chunk.requiredString("reason")
                val reason = StopReason.entries.first { it.wire == wire }
                val failed = reason == StopReason.ERROR || reason == StopReason.ABORTED
                check(failed == (type == "error"))
                check(failed || open.isEmpty())
                check(reason != StopReason.TOOL_USE || calls.isNotEmpty())
                result = snapshot(reason, chunk)
                return
            }
            "start" -> Unit
            else -> update(type, chunk)
        }
        emit(AssistantFrame(type, snapshot(), JsonObject(chunk - "type")))
    }

    private fun update(type: String, event: JsonObject) {
        val kind = type.substringBefore('_')
        val phase = type.substringAfter('_')
        val raw = event["contentIndex"] as? JsonPrimitive
        val index = raw?.takeUnless { it.isString }?.content?.toIntOrNull()
        val starting = phase == "start"
        if (index == null || (starting && index != blocks.size) || (!starting && index !in open)) {
            problem = "Invalid contentIndex in pi-messages event"
            error("Invalid index")
        }
        if (starting) {
            blocks.add(when (kind) {
                "text", "thinking" -> buildJsonObject { put("type", kind); put(kind, "") }
                "toolcall" -> {
                    val id = event.requiredString("id")
                    val name = event.requiredString("toolName")
                    check(id.isNotBlank() && name.isNotBlank() && calls.add(id))
                    ToolCall(id, name, JsonObject(emptyMap())).fields
                }
                else -> error("Invalid block type")
            })
            open[index] = if (kind == "toolcall") ToolCallArgumentsStream() else null
            return
        }
        val block = blocks[index]
        check(kind == block.string("type")?.lowercase())
        blocks[index] = when (phase) {
            "delta" -> {
                val delta = event.requiredString("delta")
                val parser = open[index]
                val field = if (parser != null) "arguments" to parser.append(delta)
                    else kind to JsonPrimitive(block.requiredString(kind) + delta)
                JsonObject(block + field)
            }
            "end" -> {
                open.remove(index)
                if (kind == "toolcall") {
                    // The gateway may correct the streamed preview in the final call.
                    val call = event.getValue("toolCall").jsonObject
                    check(call.string("type") == "toolCall" && call["arguments"] is JsonObject)
                    check(call["id"] == block["id"] && call["name"] == block["name"])
                    call
                } else buildJsonObject {
                    put("type", kind)
                    put(kind, event.requiredString("content"))
                    event["contentSignature"]?.let { put("${kind}Signature", it) }
                    if (kind == "thinking") event["redacted"]?.let { put("redacted", it) }
                }
            }
            else -> error("Invalid block event")
        }
    }

    private fun snapshot(reason: StopReason? = null, event: JsonObject? = null) = Message(buildJsonObject {
        initial.fields.forEach { (name, value) -> put(name, value) }
        put("content", JsonArray(blocks.toList()))
        put("stopReason", reason?.wire ?: "pending")
        if (event == null) return@buildJsonObject
        val failed = event.string("type") == "error"
        put("usage", event.getValue("usage").jsonObject)
        for (name in listOf("responseId", "responseModel", "providerThinkingLevel")) {
            val value = event.string(name) ?: continue
            if (!failed || request.safePiDetail(value) != null) put(name, value)
        }
        if (failed) {
            put("errorMessage", request.safePiDetail(event.string("errorMessage")) ?: "Pi gateway request failed")
        }
        (event["rewrite"] as? JsonObject)?.let { rewrite ->
            putJsonArray("diagnostics") { add(rewriteDiagnostic(rewrite)) }
        }
    })

    private fun rewriteDiagnostic(rewrite: JsonObject) = buildJsonObject {
        put("type", "pi_messages_rewrite")
        put("timestamp", nowMs())
        putJsonObject("details") {
            request.safePiDetail(rewrite.string("policyId"))?.let { put("policyId", it) }
            val fields = listOf("policyVersion", "changed", "tokenCountChange", "messageCountChange", "systemPromptChanged")
            for (field in fields) {
                val value = rewrite[field] as? JsonPrimitive
                if (value != null && !value.isString) put(field, value)
            }
        }
    }

    override suspend fun finish() = result ?: failure(StopReason.ERROR, "pi-messages stream ended without a terminal event")

    override suspend fun httpFailure(status: Int, body: Flow<ByteArray>): String? {
        result = request.piHttpFailure(status, body)
        return result?.fields?.string("errorMessage")
    }

    override fun failure(reason: StopReason, error: String): Message {
        if (reason == StopReason.ABORTED) return Message.assistant(request.model, emptyList(), reason, error = error)
        val message = if (request.options.string("apiKey").isNullOrBlank()) "No API key provided" else problem ?: error
        return result?.takeIf { it.stopReason == StopReason.ERROR }
            ?: Message.assistant(request.model, emptyList(), reason, error = message)
    }
}

private fun JsonObject.requiredString(name: String): String {
    val value = getValue(name).jsonPrimitive
    require(value.isString)
    return value.content
}
