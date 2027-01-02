package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.AssistantFrame
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.ModelRequest
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.ToolCall
import cc.unitmesh.autodev.ai.Transcript
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.ai.textBlock
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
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
import kotlinx.serialization.json.putJsonObject
import java.net.URI
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Bedrock Converse adapter with AWS Signature Version 4. Secrets stay in the request options. */
class BedrockConverse(
    private val accessKey: String,
    private val secretKey: String,
    private val region: String,
    private val sessionToken: String? = null,
) : ModelStream, AutoCloseable {
    private val client = HttpClient(CIO) {
        install(HttpTimeout) {
            requestTimeoutMillis = 120_000
            socketTimeoutMillis = 120_000
        }
    }

    override suspend fun stream(request: ModelRequest, emit: suspend (AssistantFrame) -> Unit): Message {
        val url = bedrockConverseUrl(request.model.fields.string("baseUrl"), region, request.model.id)
        requireBedrockTransport(url)
        val body = converseBody(request).toString()
        val headers = sign("POST", url, body)
        val response = client.post(url) {
            contentType(ContentType.Application.Json)
            headers.forEach { (key, value) -> header(key, value) }
            setBody(body)
        }
        val text = response.readBoundedText()
        if (response.status.value !in 200..299) {
            return Message.assistant(request.model, listOf(textBlock(text.take(500))), StopReason.ERROR, error = "Bedrock HTTP ${response.status.value}")
        }
        val message = decodeConverse(request, Json.parseToJsonElement(text).jsonObject)
        emit(AssistantFrame("start", message))
        return message
    }

    private fun sign(method: String, url: String, body: String): Map<String, String> {
        val uri = URI(url)
        val now = Instant.now().atOffset(ZoneOffset.UTC)
        val amzDate = now.format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"))
        val date = now.format(DateTimeFormatter.ofPattern("yyyyMMdd"))
        val payloadHash = sha256Hex(body)
        val host = uri.host
        val canonicalHeaders = buildString {
            append("content-type:application/json\n")
            append("host:$host\n")
            append("x-amz-date:$amzDate\n")
            if (!sessionToken.isNullOrBlank()) append("x-amz-security-token:$sessionToken\n")
        }
        val signedHeaders = if (sessionToken.isNullOrBlank()) "content-type;host;x-amz-date" else "content-type;host;x-amz-date;x-amz-security-token"
        val canonical = "$method\n${canonicalPath(uri)}\n\n$canonicalHeaders\n$signedHeaders\n$payloadHash"
        val scope = "$date/$region/bedrock/aws4_request"
        val stringToSign = "AWS4-HMAC-SHA256\n$amzDate\n$scope\n${sha256Hex(canonical)}"
        val signingKey = hmac(hmac(hmac(hmac("AWS4$secretKey".toByteArray(), date), region), "bedrock"), "aws4_request")
        val signature = hmac(signingKey, stringToSign).joinToString("") { "%02x".format(it) }
        return buildMap {
            put("Authorization", "AWS4-HMAC-SHA256 Credential=$accessKey/$scope, SignedHeaders=$signedHeaders, Signature=$signature")
            put("X-Amz-Date", amzDate)
            put("X-Amz-Content-Sha256", payloadHash)
            if (!sessionToken.isNullOrBlank()) put("X-Amz-Security-Token", sessionToken)
        }
    }

    override fun close() = client.close()
}

internal fun bedrockConverseUrl(baseUrl: String?, region: String, modelId: String): String {
    val encoded = encodeModelId(modelId)
    val root = baseUrl?.trimEnd('/') ?: "https://bedrock-runtime.$region.amazonaws.com"
    return if (root.contains("/model/")) root else "$root/model/$encoded/converse"
}

internal fun encodeModelId(modelId: String): String =
    java.net.URLEncoder.encode(modelId, Charsets.UTF_8).replace("+", "%20")

internal fun canonicalPath(uri: URI): String {
    val raw = uri.rawPath?.ifBlank { "/" } ?: "/"
    return raw.split('/').joinToString("/") { segment ->
        if (segment.isEmpty()) "" else encodeModelId(java.net.URLDecoder.decode(segment, Charsets.UTF_8))
    }.ifBlank { "/" }
}

internal fun converseBody(request: ModelRequest): JsonObject = buildJsonObject {
    val prompt = Transcript.systemPrompt(request.messages)
    if (prompt.isNotBlank()) {
        put("system", buildJsonArray { add(buildJsonObject { put("text", prompt) }) })
    }
    val tools = Transcript.tools(request.messages)
    if (tools.isNotEmpty()) {
        putJsonObject("toolConfig") {
            put("tools", buildJsonArray {
                tools.values.forEach { tool ->
                    add(buildJsonObject {
                        putJsonObject("toolSpec") {
                            put("name", tool["name"] ?: JsonPrimitive(""))
                            put("description", tool["description"] ?: JsonPrimitive(""))
                            putJsonObject("inputSchema") { put("json", tool["parameters"] ?: JsonObject(emptyMap())) }
                        }
                    })
                }
            })
        }
    }
    val messages = mutableListOf<JsonObject>()
    request.messages.filter { it.role != "system" }.forEach { message ->
        when (message.role) {
            "user" -> messages += buildJsonObject {
                put("role", "user")
                put("content", buildJsonArray { add(buildJsonObject { put("text", message.text) }) })
            }
            "assistant" -> messages += buildJsonObject {
                put("role", "assistant")
                put("content", buildJsonArray {
                    if (message.text.isNotBlank()) add(buildJsonObject { put("text", message.text) })
                    message.calls.forEach { call ->
                        add(buildJsonObject {
                            putJsonObject("toolUse") {
                                put("toolUseId", call.id)
                                put("name", call.name)
                                put("input", call.arguments)
                            }
                        })
                    }
                })
            }
            "toolResult" -> {
                val last = messages.lastOrNull()
                val block = buildJsonObject {
                    putJsonObject("toolResult") {
                        put("toolUseId", message.fields.string("toolCallId").orEmpty())
                        put("content", buildJsonArray { add(buildJsonObject { put("text", message.text) }) })
                        if (message.fields["isError"] == JsonPrimitive(true)) put("status", "error")
                    }
                }
                if (last?.string("role") == "user" && last["content"]?.jsonArray?.any { it.jsonObject.containsKey("toolResult") } == true) {
                    val merged = last["content"]!!.jsonArray + block
                    messages[messages.lastIndex] = buildJsonObject {
                        put("role", "user")
                        put("content", JsonArray(merged))
                    }
                } else {
                    messages += buildJsonObject {
                        put("role", "user")
                        put("content", buildJsonArray { add(block) })
                    }
                }
            }
        }
    }
    put("messages", JsonArray(messages))
}

internal fun decodeConverse(request: ModelRequest, json: JsonObject): Message {
    val blocks = mutableListOf<JsonObject>()
    json["output"]?.jsonObject?.get("message")?.jsonObject?.get("content")?.jsonArray.orEmpty().forEach { item ->
        val block = item.jsonObject
        block["text"]?.jsonPrimitive?.content?.let { blocks += textBlock(it) }
        block["toolUse"]?.jsonObject?.let { call ->
            val input = call["input"] as? JsonObject ?: JsonObject(emptyMap())
            blocks += ToolCall(call.string("toolUseId").orEmpty(), call.string("name").orEmpty(), input).fields
        }
    }
    val stop = when (json.string("stopReason")) {
        "tool_use" -> StopReason.TOOL_USE
        "max_tokens" -> StopReason.LENGTH
        else -> if (blocks.any { it.string("type") == "toolCall" }) StopReason.TOOL_USE else StopReason.STOP
    }
    return Message.assistant(request.model, blocks.ifEmpty { listOf(textBlock("")) }, stop)
}

private fun requireBedrockTransport(url: String) {
    val uri = URI(url)
    val host = uri.host?.lowercase().orEmpty()
    val loopback = host in setOf("127.0.0.1", "localhost", "::1")
    require(uri.scheme == "https" || (uri.scheme == "http" && loopback)) {
        "Bedrock requests require HTTPS except on loopback"
    }
}

private suspend fun io.ktor.client.statement.HttpResponse.readBoundedText(): String {
    val bytes = bodyAsChannel().readRemaining(1_048_577).readByteArray()
    require(bytes.size <= 1_048_576) { "Bedrock response exceeds 1048576 bytes" }
    return bytes.decodeToString()
}

private fun hmac(key: ByteArray, value: String): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(value.toByteArray())
}
