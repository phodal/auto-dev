package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.provider.ChatHttpRequest
import cc.unitmesh.autodev.ai.provider.ChatHttpTransport
import cc.unitmesh.autodev.ai.provider.platformChatTransport
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

internal val proxyOptionKeys = listOf(
    "temperature", "samplingParams", "maxTokens", "reasoning", "cacheRetention", "sessionId",
    "disableContinuation", "headers", "metadata", "transport", "thinkingBudgets", "maxRetryDelayMs",
)

private const val ABORTED = "Request aborted by user"
private const val EARLY_EOF = "Connection closed by proxy server before the response completed"
private class ProxyReceiverFailure(val original: Exception) : Exception()

/** A ModelStream for a Pi-compatible proxy. Each call has independent state and cancellation. */
class ProxyStream(
    private val proxyUrl: String,
    private val authToken: String,
    private val transport: ChatHttpTransport = platformChatTransport(),
) : ModelStream {
    private fun redact(detail: String): String = detail.replace(authToken, "[redacted]")

    private fun http(request: ModelRequest): ChatHttpRequest {
        val root = proxyUrl.trimEnd('/')
        require(root.isNotBlank() && authToken.isNotBlank() && authToken.none { it == '\r' || it == '\n' })
        val body = buildJsonObject {
            put("model", request.model.fields)
            putJsonObject("context") { put("messages", JsonArray(request.messages.map { it.fields })) }
            putJsonObject("options") {
                for (key in proxyOptionKeys) request.options[key]?.let { put(key, it) }
                if (request.thinkingLevel != "off") put("reasoning", request.thinkingLevel)
                request.sessionId?.let { put("sessionId", it) }
            }
        }
        val headers = mapOf("authorization" to "Bearer $authToken", "content-type" to "application/json")
        return ChatHttpRequest("$root/api/stream", headers, body.toString())
    }

    override suspend fun stream(request: ModelRequest, emit: suspend (AssistantFrame) -> Unit): Message {
        val frames = ProxyFrames(request.model, ::redact)
        val signal = request.signal
        var failure = "Invalid proxy request"
        try {
            return coroutineScope {
                signal.checkProxyActive()
                val http = http(request)
                val abort = launch {
                    signal.awaitAbort()
                    this@coroutineScope.cancel()
                }
                try {
                    failure = "Proxy request failed"
                    transport.post(http) { status, body ->
                        if (status !in 200..299) {
                            failure = "Proxy error: $status"
                            val detail = body.proxyError()?.let(::redact)
                            if (!detail.isNullOrBlank()) failure = "Proxy error: $detail"
                            error(failure)
                        }
                        failure = "Invalid proxy event"
                        val lines = ProxyLines { line ->
                            signal.checkProxyActive()
                            val event = Json.parseToJsonElement(line).jsonObject
                            val frame = frames.accept(event)
                            if (frame != null) {
                                try {
                                    emit(frame)
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: Exception) {
                                    throw ProxyReceiverFailure(error)
                                }
                            }
                            frames.terminal == null
                        }
                        body.catch {
                            failure = EARLY_EOF
                            throw it
                        }.takeWhile { lines.push(it) }.collect()
                        if (frames.terminal == null) lines.end()
                    }
                    signal.checkProxyActive()
                    frames.terminal ?: frames.failure(StopReason.ERROR, EARLY_EOF)
                } finally {
                    abort.cancel()
                }
            }
        } catch (error: ProxyReceiverFailure) {
            throw error.original
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (signal.aborted) return frames.failure(StopReason.ABORTED, ABORTED)
            if (error is CancellationException) throw error
            // Malformed data and transport exceptions can include credentials or the full prompt.
            return frames.failure(StopReason.ERROR, if (error is ProxyProtocolError) error.message ?: failure else failure)
        }
    }
}

private suspend fun AbortSignal.checkProxyActive() {
    currentCoroutineContext().ensureActive()
    if (aborted) throw CancellationException(ABORTED)
}

private suspend fun Flow<ByteArray>.proxyError(): String? = withTimeoutOrNull(1_000) {
    val buffer = ByteArray(16 * 1024)
    var count = 0
    takeWhile { chunk ->
        if (chunk.size > buffer.size - count) false
        else {
            chunk.copyInto(buffer, count)
            count += chunk.size
            true
        }
    }.collect()
    val message = Json.parseToJsonElement(buffer.decodeToString(0, count)).jsonObject["error"] as? JsonPrimitive
    message?.takeIf { it.isString }?.content
}

/** Pi uses one JSON event per data line, even without an intervening blank SSE line. */
private class ProxyLines(private val consume: suspend (String) -> Boolean) {
    private var bytes = ByteArray(1024)
    private var count = 0

    suspend fun push(chunk: ByteArray): Boolean {
        for (byte in chunk) {
            if (byte == 10.toByte() || byte == 13.toByte()) {
                if (count != 0 && !end()) return false
            } else {
                if (count == bytes.size) bytes = bytes.copyOf(bytes.size * 2)
                bytes[count++] = byte
            }
        }
        return true
    }

    suspend fun end(): Boolean {
        val line = bytes.decodeToString(0, count, throwOnInvalidSequence = true).removePrefix("\uFEFF")
        count = 0
        if (!line.startsWith("data:")) return true
        val data = line.substring(5).trim()
        if (data == "[DONE]") return false
        return data.isEmpty() || consume(data)
    }
}
