package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.estimate.buildBaseOptions
import cc.unitmesh.autodev.ai.estimate.effectiveLevel
import cc.unitmesh.autodev.ai.projection.transformMessages
import kotlinx.serialization.json.*

internal fun ModelRequest.mistralRequest(simple: Boolean): ChatHttpRequest {
    require(model.api == "mistral-conversations")
    val base = requireNotNull(model.fields.string("baseUrl")).trimEnd('/')
    require(base.isNotBlank())
    val endpoint = if (base.endsWith("/v1")) "$base/chat/completions" else "$base/v1/chat/completions"
    val key = requireNotNull(options.chatText("apiKey"))
    require(key.isNotBlank() && key.none(Char::isWhitespace))
    val session = sessionId?.takeIf { it.isNotEmpty() && options.string("cacheRetention") != "none" }
    val headers = buildMap {
        val identity = options["identity"] as? JsonObject
        val agent = (identity?.get("userAgent") as? JsonObject)?.string("custom")
        put("user-agent", agent ?: "AutoDev/3")
        put("accept", "text/event-stream")
        put("content-type", "application/json")
        put("authorization", "Bearer $key")
        if (session != null) put("x-affinity", session)
        for (source in listOf(model.fields, options)) {
            for ((name, value) in (source["headers"] as? JsonObject).orEmpty()) {
                if (value == JsonNull) remove(name.lowercase()) else put(name.lowercase(), value.jsonPrimitive.content)
            }
        }
        require(all { (name, value) ->
            name.isNotBlank() && name.none { it <= ' ' || it == ':' } && value.none { it == '\r' || it == '\n' }
        })
    }
    val compat = model.fields["compat"] as? JsonObject
    val history = if (compat?.enabled("supportsMidConvoSystemMessages") == true) messages else Transcript.collapse(messages)
    val tools = Transcript.tools(history)
    val settings = if (simple) buildBaseOptions() else options
    val body = buildJsonObject {
        put("model", model.id)
        put("stream", true)
        put("messages", mistralMessages(model, history))
        options["temperature"]?.let {
            require(it is JsonPrimitive && !it.isString && it.doubleOrNull?.isFinite() == true)
            put("temperature", it)
        }
        settings.string("maxTokens")?.toIntOrNull()?.let {
            require(it > 0)
            put("max_tokens", it)
        }
        options["toolChoice"]?.let { put("tool_choice", it) }
        if (session != null) put("prompt_cache_key", session)
        if (!simple || "promptMode" in options || "reasoningEffort" in options) {
            options["promptMode"]?.let { put("prompt_mode", it) }
            options["reasoningEffort"]?.let { put("reasoning_effort", it) }
        } else if (model.fields.enabled("reasoning")) {
            val level = if (thinkingLevel == "off") "off" else effectiveLevel(model, thinkingLevel)
            val levels = model.fields["thinkingLevelMap"] as? JsonObject
            val effort = if (levels == null || level == "off") levels?.string("off") else levels.string(level) ?: "high"
            if (levels == null && level != "off") put("prompt_mode", "reasoning")
            if (effort != null) put("reasoning_effort", effort)
        }
        if (tools.isNotEmpty()) putJsonArray("tools") {
            for (tool in tools.values) addJsonObject {
                val strict = tool.strictParameters(compat?.enabled("supportsStrictMode") == true)
                put("type", "function")
                putJsonObject("function") {
                    put("name", tool.getValue("name"))
                    put("description", tool.getValue("description"))
                    put("parameters", strict ?: tool.getValue("parameters"))
                    put("strict", strict != null)
                }
            }
        }
    }
    return ChatHttpRequest(endpoint, headers, body.toString())
}

/** The wire protocol requires nine alphanumeric characters, including for cross-provider replays. */
internal fun mistralCallId(id: String, attempt: Int = 0): String {
    val clean = id.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
    if (attempt == 0 && clean.length == 9) return clean
    val seed = clean.ifEmpty { id }
    return providerShortHash(if (attempt == 0) seed else "$seed:$attempt").take(9)
}

private fun mistralImage(block: JsonObject) = buildJsonObject {
    val mime = requireNotNull(block.string("mimeType"))
    val data = requireNotNull(block.string("data"))
    put("type", "image_url")
    put("image_url", "data:$mime;base64,$data")
}

private fun mistralMessages(model: Model, history: List<Message>) = buildJsonArray {
    val ids = mutableMapOf<String, String>()
    val reserved = mutableSetOf<String>()
    val projected = transformMessages(history, model) { id, _, _ ->
        ids.getOrPut(id) {
            var attempt = 0
            var candidate = mistralCallId(id)
            while (!reserved.add(candidate)) candidate = mistralCallId(id, ++attempt)
            candidate
        }
    }
    for ((index, message) in projected.withIndex()) {
        val blocks = message.fields.objects("content")
        when (message.role) {
            "system" -> {
                val text = if (index == 0) Transcript.systemPrompt(listOf(message)) else Transcript.renderUpdate(message)
                if (text.isNotEmpty()) addJsonObject {
                    put("role", "system")
                    put("content", text.responsesText())
                }
            }
            "user" -> if (message.content is JsonPrimitive || blocks.isNotEmpty()) addJsonObject {
                put("role", "user")
                if (message.content is JsonPrimitive) put("content", message.text.responsesText())
                else putJsonArray("content") {
                    for (part in blocks) when (part.string("type")) {
                        "text" -> add(textBlock(part.string("text").orEmpty().responsesText()))
                        "image" -> add(mistralImage(part))
                    }
                }
            }
            "assistant" -> {
                val parts = buildJsonArray {
                    for (block in blocks) when (block.string("type")) {
                        "text" -> block.string("text")?.takeIf { it.isNotBlank() }?.let { add(textBlock(it.responsesText())) }
                        "thinking" -> block.string("thinking")?.takeIf { it.isNotBlank() }?.let {
                            addJsonObject {
                                put("type", "thinking")
                                putJsonArray("thinking") { add(textBlock(it.responsesText())) }
                            }
                        }
                    }
                }
                val calls = message.calls
                if (parts.isEmpty() && calls.isEmpty()) continue
                addJsonObject {
                    put("role", "assistant")
                    put("prefix", false)
                    if (parts.isNotEmpty()) put("content", parts)
                    if (calls.isNotEmpty()) putJsonArray("tool_calls") {
                        for (call in calls) addJsonObject {
                            put("id", call.id)
                            put("type", "function")
                            put("index", 0)
                            putJsonObject("function") {
                                put("name", call.name)
                                put("arguments", call.arguments.toString())
                            }
                        }
                    }
                }
            }
            "toolResult" -> addJsonObject {
                val images = blocks.filter { it.string("type") == "image" }
                val prefix = if (message.fields.enabled("isError")) "[tool error] " else ""
                val text = message.text.trim().responsesText().ifEmpty {
                    if (images.isEmpty()) "(no tool output)" else "(see attached image)"
                }
                put("role", "tool")
                put("tool_call_id", message.fields.getValue("toolCallId"))
                message.fields["toolName"]?.let { put("name", it) }
                putJsonArray("content") {
                    add(textBlock(prefix + text))
                    for (image in images) add(mistralImage(image))
                }
            }
        }
    }
}
