package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.AssistantFrame
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.ModelRequest
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.Transcript
import cc.unitmesh.autodev.ai.contentText
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.ai.textBlock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.random.Random

/** Gemini generateContent adapter. Credentials stay on the request and are never logged. */
class GeminiMessages(private val transport: ChatHttpTransport = platformChatTransport()) : ModelStream {
    override suspend fun stream(request: ModelRequest, emit: suspend (AssistantFrame) -> Unit): Message {
        return try {
            generate(request, emit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Message.assistant(request.model, listOf(textBlock("")), StopReason.ERROR, error = failure.message ?: "Gemini transport failed")
        }
    }

    private suspend fun generate(request: ModelRequest, emit: suspend (AssistantFrame) -> Unit): Message {
        if (request.signal.aborted) throw CancellationException("Request aborted")
        val base = requireNotNull(request.model.fields.string("baseUrl")).trimEnd('/')
        val key = request.options.string("apiKey").orEmpty()
        val url = "$base/models/${request.model.id}:generateContent"
        val headers = buildMap {
            put("Content-Type", "application/json")
            if (key.isNotBlank()) put("x-goog-api-key", key)
        }
        val body = geminiBody(request).toString()
        var status = 0
        val chunks = mutableListOf<ByteArray>()
        transport.post(ChatHttpRequest(url, headers, body)) { code, stream ->
            if (request.signal.aborted) throw CancellationException("Request aborted")
            status = code
            chunks += stream.collectBytes()
        }
        if (request.signal.aborted) throw CancellationException("Request aborted")
        val text = chunks.fold(ByteArray(0)) { acc, part -> acc + part }.decodeToString()
        if (status !in 200..299) {
            return Message.assistant(request.model, listOf(textBlock(text.take(500))), StopReason.ERROR, error = "Gemini HTTP $status")
        }
        val json = Json.parseToJsonElement(text).jsonObject
        val candidate = json["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
        val parts = candidate?.get("content")?.jsonObject?.get("parts")?.jsonArray.orEmpty()
        val content = parts.mapNotNull { part ->
            val obj = part.jsonObject
            obj["text"]?.jsonPrimitive?.content?.let(::textBlock)
                ?: obj["functionCall"]?.jsonObject?.let { call ->
                    val name = call["name"]?.jsonPrimitive?.content ?: "unknown"
                    val id = call["id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                        ?: "gemini-${name}-${Random.nextLong().toULong().toString(16)}"
                    buildJsonObject {
                        put("type", "toolCall")
                        put("id", id)
                        put("name", name)
                        put("arguments", call["args"] ?: JsonObject(emptyMap()))
                    }
                }
        }
        val finish = candidate?.get("finishReason")?.jsonPrimitive?.content
        val stop = when {
            content.any { it.string("type") == "toolCall" } -> StopReason.TOOL_USE
            finish == "MAX_TOKENS" -> StopReason.LENGTH
            finish == "SAFETY" || finish == "RECITATION" -> StopReason.ERROR
            else -> StopReason.STOP
        }
        val usage = geminiUsage(json["usageMetadata"] as? JsonObject)
        val message = Message.assistant(request.model, content.ifEmpty { listOf(textBlock("")) }, stop, usage)
        emit(AssistantFrame("start", message))
        return message
    }
}

internal fun geminiBody(request: ModelRequest): JsonObject = buildJsonObject {
    val prompt = Transcript.systemPrompt(request.messages)
    if (prompt.isNotBlank()) {
        put("systemInstruction", buildJsonObject {
            put("parts", buildJsonArray { add(buildJsonObject { put("text", prompt) }) })
        })
    }
    put("contents", buildJsonArray {
        request.messages.filter { it.role != "system" }.forEach { message ->
            add(buildJsonObject {
                put("role", if (message.role == "assistant") "model" else "user")
                put("parts", geminiParts(message))
            })
        }
    })
    val tools = Transcript.tools(request.messages)
    if (tools.isNotEmpty()) {
        put("tools", buildJsonArray {
            add(buildJsonObject {
                put("functionDeclarations", buildJsonArray {
                    tools.values.forEach { tool ->
                        add(buildJsonObject {
                            put("name", tool.string("name"))
                            put("description", tool.string("description") ?: "")
                            tool["parameters"]?.let { put("parameters", it) }
                        })
                    }
                })
            })
        })
    }
    val options = request.options
    val generation = buildJsonObject {
        options.string("maxTokens")?.toIntOrNull()?.let { put("maxOutputTokens", it) }
        options.string("temperature")?.toDoubleOrNull()?.let { put("temperature", it) }
    }
    if (generation.isNotEmpty()) put("generationConfig", generation)
}

private fun geminiParts(message: Message): JsonArray = buildJsonArray {
    val blocks = (message.content as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
    if (message.role == "toolResult") {
        add(buildJsonObject {
            put("functionResponse", buildJsonObject {
                put("name", message.fields.string("toolName") ?: message.fields.string("name") ?: "tool")
                put("response", buildJsonObject { put("output", message.text) })
            })
        })
        return@buildJsonArray
    }
    if (message.role == "assistant") {
        if (message.text.isNotBlank()) add(buildJsonObject { put("text", message.text) })
        message.calls.forEach { call ->
            add(buildJsonObject {
                put("functionCall", buildJsonObject {
                    put("name", call.name)
                    put("args", call.arguments)
                })
            })
        }
        if (message.text.isBlank() && message.calls.isEmpty()) add(buildJsonObject { put("text", "") })
        return@buildJsonArray
    }
    blocks.forEach { block ->
        when (block.string("type")) {
            "image" -> add(buildJsonObject {
                put("inlineData", buildJsonObject {
                    put("mimeType", block.string("mimeType") ?: "image/png")
                    put("data", block.string("data").orEmpty())
                })
            })
            else -> block.string("text")?.let { add(buildJsonObject { put("text", it) }) }
        }
    }
    if (blocks.isEmpty()) add(buildJsonObject { put("text", contentText(message.content)) })
}

private fun geminiUsage(metadata: JsonObject?): JsonObject = buildJsonObject {
    val input = metadata?.get("promptTokenCount")?.jsonPrimitive?.content?.toLongOrNull() ?: 0
    val output = metadata?.get("candidatesTokenCount")?.jsonPrimitive?.content?.toLongOrNull() ?: 0
    put("input", input)
    put("output", output)
    put("cacheRead", 0)
    put("cacheWrite", 0)
    put("totalTokens", metadata?.get("totalTokenCount")?.jsonPrimitive?.content?.toLongOrNull() ?: (input + output))
    put("cost", buildJsonObject {
        put("input", 0)
        put("output", 0)
        put("cacheRead", 0)
        put("cacheWrite", 0)
        put("total", 0)
    })
}

private suspend fun Flow<ByteArray>.collectBytes(): ByteArray {
    val parts = toList()
    val size = parts.sumOf { it.size }
    val out = ByteArray(size)
    var offset = 0
    for (part in parts) {
        part.copyInto(out, offset)
        offset += part.size
    }
    return out
}
