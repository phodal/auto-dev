package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.AssistantFrame
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.ModelRequest
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.contentText
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.ai.textBlock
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

/** Gemini generateContent adapter. Credentials stay on the request and are never logged. */
class GeminiMessages(private val transport: ChatHttpTransport = platformChatTransport()) : ModelStream {
    override suspend fun stream(request: ModelRequest, emit: suspend (AssistantFrame) -> Unit): Message {
        return try {
            generate(request, emit)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Message.assistant(request.model, listOf(textBlock("")), StopReason.ERROR, error = "Gemini transport failed")
        }
    }

    private suspend fun generate(request: ModelRequest, emit: suspend (AssistantFrame) -> Unit): Message {
        val base = requireNotNull(request.model.fields.string("baseUrl")).trimEnd('/')
        val key = request.options.string("apiKey").orEmpty()
        val url = "$base/models/${request.model.id}:generateContent" + if (key.isBlank()) "" else "?key=$key"
        val body = buildJsonObject {
            put("contents", buildJsonArray {
                request.messages.filter { it.role == "user" || it.role == "assistant" }.forEach { message ->
                    add(buildJsonObject {
                        put("role", if (message.role == "assistant") "model" else "user")
                        put("parts", buildJsonArray { add(buildJsonObject { put("text", message.text) }) })
                    })
                }
            })
            val tools = request.messages.firstOrNull { it.role == "system" }?.fields?.get("tools") as? JsonArray
            if (!tools.isNullOrEmpty()) {
                put("tools", buildJsonArray {
                    add(buildJsonObject {
                        put("functionDeclarations", buildJsonArray {
                            tools.filterIsInstance<JsonObject>().forEach { tool ->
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
        }
        var status = 0
        val chunks = mutableListOf<ByteArray>()
        transport.post(ChatHttpRequest(url, mapOf("Content-Type" to "application/json"), body.toString())) { code, stream ->
            status = code
            chunks += stream.collectBytes()
        }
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
                    buildJsonObject {
                        put("type", "toolCall")
                        put("id", call["name"]?.jsonPrimitive?.content ?: "gemini-call")
                        put("name", call["name"]?.jsonPrimitive?.content ?: "unknown")
                        put("arguments", call["args"] ?: JsonObject(emptyMap()))
                    }
                }
        }
        val stop = if (content.any { it.string("type") == "toolCall" }) StopReason.TOOL_USE else StopReason.STOP
        val message = Message.assistant(request.model, content.ifEmpty { listOf(textBlock("")) }, stop)
        emit(AssistantFrame("start", message))
        return message
    }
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
