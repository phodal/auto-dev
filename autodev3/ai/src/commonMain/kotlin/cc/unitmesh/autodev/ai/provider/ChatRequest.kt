package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.estimate.buildBaseOptions
import cc.unitmesh.autodev.ai.projection.transformMessages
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
    val headers = mutableMapOf("content-type" to "application/json", "accept" to "text/event-stream")
    options.string("apiKey")?.takeIf { it.isNotBlank() }?.let { headers["authorization"] = "Bearer $it" }
    for (source in listOf(model.fields, options)) {
        for ((key, value) in (source["headers"] as? JsonObject).orEmpty()) {
            val name = key.lowercase()
            if (value == JsonNull) headers.remove(name) else headers[name] = value.jsonPrimitive.content
        }
    }
    val compat = model.fields["compat"] as? JsonObject
    val resolved = buildBaseOptions()
    val body = buildJsonObject {
        put("model", model.id)
        put("stream", true)
        if (compat?.get("supportsUsageInStreaming") != JsonPrimitive(false)) {
            putJsonObject("stream_options") { put("include_usage", true) }
        }
        if (compat?.get("supportsStore") == JsonPrimitive(true)) put("store", false)
        options["temperature"]?.let { put("temperature", it) }
        resolved["maxTokens"]?.let {
            val legacy = compat?.string("maxTokensField") == "max_tokens"
            put(if (legacy) "max_tokens" else "max_completion_tokens", it)
        }
        options["toolChoice"]?.let { put("tool_choice", it) }
        if (thinkingLevel != "off" && model.fields["reasoning"] == JsonPrimitive(true) &&
            compat?.get("supportsReasoningEffort") != JsonPrimitive(false)
        ) put("reasoning_effort", thinkingLevel)

        put("messages", chatMessages(transformMessages(messages, model)))
        val tools = Transcript.tools(messages)
        if (tools.isNotEmpty()) putJsonArray("tools") {
            for (tool in tools.values) addJsonObject {
                put("type", "function")
                putJsonObject("function") {
                    for (key in listOf("name", "description")) put(key, tool.getValue(key))
                    val supported = compat?.get("supportsStrictMode") != JsonPrimitive(false)
                    val strict = tool.strictParameters(supported)
                    put("parameters", strict ?: tool.getValue("parameters"))
                    if (supported && "constrainedSampling" in tool) put("strict", strict != null)
                }
            }
        }
        (resolved["samplingParams"] as? JsonObject)?.forEach { (name, value) ->
            // The selected model, tool capability set, and history are owned by the host.
            require(name !in setOf("model", "messages", "tools", "stream", "apiKey", "headers"))
            put(name, value)
        }
    }
    return ChatHttpRequest("$base/chat/completions", headers, body.toString())
}

private fun chatMessages(messages: List<Message>) = buildJsonArray {
    val prompt = Transcript.systemPrompt(messages)
    if (prompt.isNotEmpty()) addJsonObject {
        put("role", "system")
        put("content", prompt)
    }
    val attachments = mutableListOf<JsonObject>()
    fun flushAttachments() {
        if (attachments.isEmpty()) return
        addJsonObject {
            put("role", "user")
            put("content", JsonArray(attachments.toList()))
        }
        attachments.clear()
    }
    for (message in messages) {
        if (message.role != "toolResult") flushAttachments()
        when (message.role) {
            "user" -> addJsonObject {
                put("role", "user")
                val blocks = message.fields.objects("content")
                if (blocks.none { it.string("type") == "image" }) put("content", message.text)
                else putJsonArray("content") {
                    for (block in blocks) when (block.string("type")) {
                        "text" -> add(textBlock(block.getValue("text").jsonPrimitive.content))
                        "image" -> add(imagePart(block))
                    }
                }
            }
            "assistant" -> {
                if (message.stopReason in listOf(StopReason.ERROR, StopReason.ABORTED)) continue
                val calls = message.calls
                val text = message.text
                if (text.isEmpty() && calls.isEmpty()) continue
                addJsonObject {
                    put("role", "assistant")
                    put("content", if (text.isEmpty()) JsonNull else JsonPrimitive(text))
                    if (calls.isNotEmpty()) putJsonArray("tool_calls") {
                        for (call in calls) addJsonObject {
                            put("id", call.id)
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", call.name)
                                put("arguments", call.arguments.toString())
                            }
                        }
                    }
                }
            }
            "toolResult" -> addJsonObject {
                val images = message.fields.objects("content").filter { it.string("type") == "image" }
                attachments.addAll(images.map(::imagePart))
                put("role", "tool")
                put("tool_call_id", message.fields.getValue("toolCallId"))
                put("content", message.text.ifBlank {
                    if (images.isEmpty()) "(no tool output)" else "(see attached image)"
                })
            }
        }
    }
    flushAttachments()
}

private fun imagePart(block: JsonObject) = buildJsonObject {
    val mime = requireNotNull(block.string("mimeType"))
    val data = requireNotNull(block.string("data"))
    put("type", "image_url")
    putJsonObject("image_url") { put("url", "data:$mime;base64,$data") }
}
