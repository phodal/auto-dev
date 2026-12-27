package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.estimate.buildBaseOptions
import cc.unitmesh.autodev.ai.identity.ClientIdentityTarget
import cc.unitmesh.autodev.ai.identity.getIdentityHeaders
import cc.unitmesh.autodev.ai.identity.getOpenCodeSessionHeaders
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.*

/** Sensitive wire data. Keep the default identity-only string representation. */
class ChatHttpRequest(val url: String, val headers: Map<String, String>, val body: String)

/** Deliver headers once, then let the receiver collect the body within this call. */
fun interface ChatHttpTransport {
    suspend fun post(request: ChatHttpRequest, receive: suspend (status: Int, body: Flow<ByteArray>) -> Unit)
}

internal fun ModelRequest.chatRequest(): ChatHttpRequest {
    val base = requireNotNull(model.fields.string("baseUrl")).trimEnd('/')
    require(base.isNotBlank())
    val compat = model.chatCompat()
    val cache = ChatCache(this, compat)
    val level = chatLevel()
    val resolved = buildBaseOptions(model, messages, options, thinkingLevel = level)
    val limit = resolved.string("maxTokens")?.toIntOrNull()
    val prompt = ChatPrompt(model, messages, compat)
    val tools = prompt.tools
    val sendEmptyTools = tools.isEmpty() && compat.chatFlag("requiresToolsWithToolHistory") && messages.any {
        it.role == "toolResult" || (it.role == "assistant" && it.calls.isNotEmpty())
    }
    val body = buildJsonObject {
        put("model", model.id)
        put("stream", true)
        if (compat.chatFlag("supportsUsageInStreaming")) {
            putJsonObject("stream_options") { put("include_usage", true) }
        }
        if (compat.chatFlag("supportsStore")) put("store", false)
        cache.key?.let { put("prompt_cache_key", it) }
        if (cache.long) put("prompt_cache_retention", "24h")
        if (limit != null) {
            val legacy = compat.string("maxTokensField") == "max_tokens"
            put(if (legacy) "max_tokens" else "max_completion_tokens", limit)
        }
        options["temperature"]?.let {
            require(it is JsonPrimitive && !it.isString && it.doubleOrNull?.isFinite() == true)
            put("temperature", it)
        }
        put("messages", cache.messages(prompt.messages(compactText = true)))
        if (tools.isNotEmpty()) {
            put("tools", cache.tools(tools))
            if (compat.chatFlag("zaiToolStream")) put("tool_stream", true)
        } else if (sendEmptyTools) put("tools", JsonArray(emptyList()))
        options["toolChoice"]?.let { put("tool_choice", toolChoice(it)) }
        compat.string("vllmPriority")?.toIntOrNull()?.let { put("priority", it) }
        chatThinking(this@chatRequest, compat, level, limit)
        chatRouting(compat)
        chatSampling(resolved["samplingParams"] as? JsonObject)
    }
    return ChatHttpRequest("$base/chat/completions", chatHeaders(cache.affinity, compat, prompt.history), body.toString())
}

private fun toolChoice(choice: JsonElement): JsonElement {
    if (choice is JsonPrimitive) {
        require(choice.content in listOf("auto", "none", "required"))
        return choice
    }
    require(choice is JsonObject)
    val type = requireNotNull(choice.string("type"))
    require(type == "function" || type == "custom")
    val name = requireNotNull((choice[type] as? JsonObject)?.string("name"))
    return buildJsonObject {
        put("type", type)
        putJsonObject(type) { put("name", name) }
    }
}

private fun ModelRequest.chatHeaders(
    session: String?, compat: JsonObject, history: List<Message>,
): Map<String, String> = buildMap {
    put("content-type", "application/json")
    put("accept", "text/event-stream")
    val target = ClientIdentityTarget(model.provider, model.fields.string("baseUrl").orEmpty())
    val identity = options["identity"] as? JsonObject
    getIdentityHeaders(target, identity).forEach { (name, value) -> put(name.lowercase(), value) }
    getOpenCodeSessionHeaders(target, sessionId)?.let { putAll(it) }
    options.string("apiKey")?.takeIf { it.isNotBlank() }?.let { put("authorization", "Bearer $it") }
    fun merge(source: JsonObject) {
        for ((key, value) in (source["headers"] as? JsonObject).orEmpty()) {
            val name = key.lowercase()
            if (value == JsonNull) remove(name) else put(name, value.jsonPrimitive.content)
        }
    }
    merge(model.fields)
    if (model.provider == "github-copilot") {
        put("x-initiator", if (history.isEmpty() || history.last().role == "user") "user" else "agent")
        put("openai-intent", "conversation-edits")
        val vision = history.any { message ->
            (message.role == "user" || message.role == "toolResult") &&
                message.fields.objects("content").any { it.string("type") == "image" }
        }
        if (vision) put("copilot-vision-request", "true")
    }
    if (session != null) {
        val format = compat.string("sessionAffinityFormat")
        if (format == "openrouter") put("x-session-id", session)
        else {
            if (format == "openai") put("session_id", session)
            put("x-client-request-id", session)
            put("x-session-affinity", session)
        }
    }
    merge(options)
    require(all { (name, value) ->
        name.isNotBlank() && name.none { it <= ' ' || it == ':' } && value.none { it == '\r' || it == '\n' }
    })
}
