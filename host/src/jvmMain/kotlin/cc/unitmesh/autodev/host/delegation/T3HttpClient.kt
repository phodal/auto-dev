package cc.unitmesh.autodev.host.delegation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

/** One Streamable HTTP exchange per tool. OAuth and credential rotation belong to the host. */
class T3HttpClient(private val endpoint: URI, private val bearer: suspend () -> String) : T3Client {
    init {
        require(endpoint.host != null && endpoint.userInfo == null && endpoint.path == "/mcp" &&
            endpoint.query == null && endpoint.fragment == null)
        require(endpoint.scheme == "https" || (endpoint.scheme == "http" && endpoint.host == "127.0.0.1"))
    }

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER).build()

    override suspend fun call(name: String, arguments: JsonObject): JsonObject = withTimeout(25_000) {
        exchange(name, arguments)
    }

    private suspend fun exchange(name: String, arguments: JsonObject): JsonObject {
        val token = bearer()
        require(token.isNotBlank())
        var session: String? = null
        var protocol = "2025-06-18"
        suspend fun post(method: String, params: JsonObject, notification: Boolean = false): JsonObject =
            runInterruptible(Dispatchers.IO) {
                val id = UUID.randomUUID().toString()
                val body = buildJsonObject {
                    put("jsonrpc", "2.0")
                    if (!notification) put("id", id)
                    put("method", method)
                    put("params", params)
                }
                val request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer $token")
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .apply {
                        session?.let { header("Mcp-Session-Id", it) }
                        if (method != "initialize") header("MCP-Protocol-Version", protocol)
                    }
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build()
                val response = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
                response.body().use { input ->
                    if (response.statusCode() !in 200..299) throw IOException("T3 HTTP ${response.statusCode()}")
                    if (notification) return@runInterruptible JsonObject(emptyMap())
                    session = response.headers().firstValue("Mcp-Session-Id").orElse(session)
                    val bytes = input.readNBytes(MAX_BYTES + 1)
                    verify(bytes.size <= MAX_BYTES)
                    val content = bytes.decodeToString(throwOnInvalidSequence = true)
                    val frames = if (response.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream")) {
                        content.replace("\r\n", "\n").split("\n\n").map { frame ->
                            frame.lines().filter { it.startsWith("data:") }.joinToString("\n") { it.drop(5).trimStart() }
                        }
                    } else listOf(content)
                    val envelope = frames.filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }
                        .singleOrNull { it.text("id") == id } ?: throw InvalidReceipt()
                    verify(envelope.text("jsonrpc") == "2.0" && "error" !in envelope)
                    envelope["result"] as? JsonObject ?: throw InvalidReceipt()
                }
            }
        val initialization = post("initialize", buildJsonObject {
            put("protocolVersion", protocol)
            putJsonObject("capabilities") {}
            putJsonObject("clientInfo") { put("name", "autodev"); put("version", "4") }
        })
        protocol = initialization.id("protocolVersion")
        post("notifications/initialized", JsonObject(emptyMap()), notification = true)
        val result = post("tools/call", buildJsonObject { put("name", name); put("arguments", arguments) })
        verify(!result.containsKey("isError") || result["isError"] == JsonPrimitive(false))
        return result["structuredContent"] as? JsonObject ?: throw InvalidReceipt()
    }

    private companion object { const val MAX_BYTES = 8 * 1024 * 1024 }
}
