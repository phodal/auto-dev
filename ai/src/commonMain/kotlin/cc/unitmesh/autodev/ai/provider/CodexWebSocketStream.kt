package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** Continuation state is valid only on the same authenticated connection. */
internal class CodexContinuation(
    private val body: JsonObject,
    private val responseId: String,
    private val responseItems: JsonArray,
) {
    fun next(request: JsonObject): JsonObject {
        if (body - variableFields != request - variableFields) return request
        val input = request.getValue("input").jsonArray
        val previous = body.getValue("input").jsonArray
        val count = previous.size + responseItems.size
        if (input.size < count || input.subList(0, previous.size) != previous ||
            input.subList(previous.size, count) != responseItems
        ) return request
        return JsonObject(request + mapOf(
            "previous_response_id" to JsonPrimitive(responseId),
            "input" to JsonArray(input.drop(count)),
        ))
    }

    private companion object {
        val variableFields = setOf("input", "previous_response_id", "max_output_tokens")
    }
}

private class CodexApiFailure(val code: String?) : Exception()
private class CodexSinkFailure(val original: Exception) : Exception()

private suspend fun <T> socketIO(block: suspend () -> T): T = try {
    block()
} catch (error: CancellationException) {
    throw error
} catch (_: Exception) {
    throw CodexSocketFailure("WebSocket closed")
}

private suspend fun CodexWebSocket.next(timeout: Long?): String {
    if (timeout == null) return socketIO { receive() }
    return withTimeoutOrNull(timeout) { socketIO { receive() } }
        ?: throw CodexSocketFailure("WebSocket idle timeout after ${timeout}ms")
}

private fun JsonObject.errorCode(): String? {
    val details = (get("response") as? JsonObject) ?: this
    return (details["error"] as? JsonObject)?.string("code") ?: details.string("code")
}

/** Null permits SSE only before streaming starts. Provider rejection never triggers transport fallback. */
internal suspend fun CodexWebSocketSessions.stream(
    request: ModelRequest, http: ChatHttpRequest, wire: CodexRequest,
    observe: (suspend (JsonObject) -> Unit)?, emit: suspend (AssistantFrame) -> Unit,
): Message? {
    val key = key(request, http)
    if (disabled(key)) {
        failure(key, null, fallback = true)
        return null
    }
    val cached = request.options.string("transport") != "websocket"
    val connectTimeout = request.options.string("websocketConnectTimeoutMs")?.toLongOrNull()?.takeIf { it > 0 } ?: 15_000
    val idleTimeout = request.options.string("timeoutMs")?.toLongOrNull()?.takeIf { it > 0 }
    val url = when {
        http.url.startsWith("https://") -> "wss://" + http.url.removePrefix("https://")
        http.url.startsWith("http://") -> "ws://" + http.url.removePrefix("http://")
        else -> return Message.assistant(request.model, emptyList(), StopReason.ERROR, error = "Invalid Codex endpoint")
    }
    val headers = http.headers.toMutableMap().apply {
        remove("accept")
        remove("content-type")
        put("openai-beta", "responses_websockets=2026-02-06")
        val id = get("session-id") ?: uuidv7()
        put("x-client-request-id", id)
        put("session-id", id)
    }
    val body = Json.parseToJsonElement(http.body).jsonObject
    var retriedLimit = false
    var retriedMissing = false
    while (true) {
        var started = false
        var published = false
        var continued = false
        val events = wire.decoder(request, { frame ->
            if (frame.type != "start") published = true
            try {
                emit(frame)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                throw CodexSinkFailure(error)
            }
        }, null)
        try {
            return use(key, url, headers, connectTimeout, request.signal) { connection, reused ->
                val payload = if (cached) connection.previous?.next(body) ?: body else body
                continued = "previous_response_id" in payload
                connection.previous = null
                this.request(key, reused, cached, payload)
                val socket = connection.socket
                val frame = JsonObject(payload + ("type" to JsonPrimitive("response.create"))).toString()
                socketIO { socket.send(frame) }
                while (!events.terminal) {
                    currentCoroutineContext().ensureActive()
                    if (request.signal.aborted) throw CancellationException("Request was aborted")
                    val chunk = Json.parseToJsonElement(socket.next(idleTimeout)).jsonObject
                    observe?.invoke(chunk)
                    if (request.signal.aborted) throw CancellationException("Request was aborted")
                    val type = chunk.string("type") ?: continue
                    if (type == "error" || type == "response.failed") throw CodexApiFailure(chunk.errorCode())
                    if (!started) {
                        started = true
                        events.start()
                    }
                    events.chunk(chunk)
                }
                val result = events.finish()
                val id = result.fields.string("responseId")
                if (cached && key != null && !id.isNullOrBlank() && result.stopReason != StopReason.ERROR) {
                    val items = responsesPrompt(request.model, listOf(result), JsonObject(emptyMap()), wire.grammarProperties)
                        .input.filterNot { it.jsonObject.string("type") in setOf("function_call_output", "custom_tool_call_output") }
                    connection.previous = CodexContinuation(body, id, JsonArray(items))
                }
                result
            }
        } catch (problem: CodexApiFailure) {
            when (problem.code) {
                "previous_response_not_found" -> if (continued && !published && !retriedMissing) {
                    retriedMissing = true
                    continue
                }
                "websocket_connection_limit_reached" -> {
                    if (!started && !retriedLimit) {
                        retriedLimit = true
                        continue
                    }
                    return events.failure(StopReason.ERROR, "WebSocket connection limit reached")
                }
            }
            return events.failure(StopReason.ERROR, "Codex WebSocket request failed")
        } catch (problem: CodexSocketFailure) {
            if (request.signal.aborted) return events.failure(StopReason.ABORTED, "Request was aborted")
            failure(key, problem.diagnostic, fallback = !started)
            return if (started) events.failure(StopReason.ERROR, problem.diagnostic) else null
        } catch (problem: CodexSinkFailure) {
            throw problem.original
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            return events.failure(StopReason.ABORTED, "Request was aborted")
        } catch (_: Exception) {
            return events.failure(StopReason.ERROR, "Invalid or incomplete Codex WebSocket stream")
        }
    }
}
