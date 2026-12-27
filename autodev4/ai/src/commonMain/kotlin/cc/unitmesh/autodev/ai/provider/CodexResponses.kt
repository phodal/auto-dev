package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/** The host supplies credentials and owns the optional socket pool. SSE-only hosts need no WebSocket API. */
class CodexResponses(
    private val transport: ChatHttpTransport,
    private val sockets: CodexWebSocketSessions? = null,
    private val prepare: (suspend (JsonObject) -> JsonObject)? = null,
) : ModelStream {
    override suspend fun stream(request: ModelRequest, emit: suspend (AssistantFrame) -> Unit): Message =
        stream(request, emit, simple = true, observe = null)

    internal suspend fun stream(
        request: ModelRequest, emit: suspend (AssistantFrame) -> Unit, simple: Boolean,
        observe: (suspend (JsonObject) -> Unit)?,
    ): Message {
        if (request.signal.aborted) return Message.assistant(
            request.model, emptyList(), StopReason.ABORTED, error = "Request was aborted"
        )
        val selected = request.options.string("transport")
        if (selected != null && selected != "sse" && selected != "auto" &&
            (sockets == null || selected != "websocket" && selected != "websocket-cached")
        ) return Message.assistant(
            request.model, emptyList(), StopReason.ERROR, error = "Unavailable Codex transport"
        )
        if (request.options.string("apiKey").isNullOrBlank()) return Message.assistant(
            request.model, emptyList(), StopReason.ERROR, error = "No API key for provider: ${request.model.provider}"
        )

        val wire = CodexRequest(request, simple)
        val outgoing = try {
            val original = wire.http()
            if (prepare == null) original else {
                val changed = prepare.invoke(Json.parseToJsonElement(original.body).jsonObject)
                ChatHttpRequest(original.url, original.headers, changed.toString())
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return Message.assistant(request.model, emptyList(), StopReason.ERROR, error = "Invalid Codex Responses request")
        }
        if (request.signal.aborted) return Message.assistant(
            request.model, emptyList(), StopReason.ABORTED, error = "Request was aborted"
        )
        var started = false
        val receive: suspend (AssistantFrame) -> Unit = { frame ->
            if (frame.type != "start" || !started) {
                started = true
                emit(frame)
            }
        }
        // Plain HTTP gateways generally implement SSE only. Explicit socket requests still work on loopback.
        val useSocket = selected == "websocket" || selected == "websocket-cached" ||
            (selected != "sse" && outgoing.url.startsWith("https://"))
        if (sockets != null && useSocket) {
            sockets.stream(request, outgoing, wire, observe, receive)?.let { return it }
        }
        val timeout = request.options.string("timeoutMs")?.toLongOrNull()?.takeIf { it > 0 }
        var timedOut = false
        val http = if (timeout == null) transport else transport.withHeaderTimeout(timeout) { timedOut = true }
        val result = request.streamHttp(http, "Codex Responses", { outgoing }, receive) { receiver ->
            wire.decoder(request, receiver, observe)
        }
        val detail = when {
            result.stopReason == StopReason.ABORTED -> "Request was aborted"
            timedOut -> "Codex SSE response headers timed out after ${timeout}ms"
            else -> return result
        }
        return Message(JsonObject(result.fields + ("errorMessage" to JsonPrimitive(detail))))
    }
}

internal fun CodexRequest.decoder(
    request: ModelRequest, emit: suspend (AssistantFrame) -> Unit, observe: (suspend (JsonObject) -> Unit)?,
): StreamingCompletion {
    val tier = request.options.string("serviceTier")
    return CodexEvents(ResponsesEventDecoder(request.model, emit, { grammarProperties }, updateEffort, tier), tier, observe)
}

/** Cancel a stalled connection before headers arrive. An active body is governed by the caller's signal. */
private fun ChatHttpTransport.withHeaderTimeout(timeout: Long, expired: () -> Unit) = ChatHttpTransport { request, receive ->
    coroutineScope {
        val deadline = launch {
            delay(timeout)
            expired()
            error("Codex SSE header timeout")
        }
        try {
            post(request) { status, body ->
                deadline.cancel()
                receive(status, body)
            }
        } finally {
            deadline.cancel()
        }
    }
}

/** Preserve provider callbacks before projecting Codex-specific fields into Responses events. */
private class CodexEvents(
    private val decoder: ResponsesEventDecoder,
    private val tier: String?,
    private val observe: (suspend (JsonObject) -> Unit)?,
) : StreamingCompletion by decoder {
    private var endTurn: Boolean? = null

    override suspend fun chunk(chunk: JsonObject) {
        observe?.invoke(chunk)
        val type = chunk.string("type") ?: return
        val response = chunk["response"] as? JsonObject
        if (response != null && (type == "response.done" || type == "response.completed" || type == "response.incomplete")) {
            endTurn = (response["end_turn"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            // Codex can report "default" while billing the tier chosen by the client.
            if (response.string("service_tier") == "default" && (tier == "flex" || tier == "priority")) {
                val adjusted = JsonObject(response + ("service_tier" to JsonPrimitive(tier)))
                return decoder.chunk(JsonObject(chunk + ("response" to adjusted)))
            }
        }
        decoder.chunk(chunk)
    }

    override suspend fun finish(): Message {
        val output = decoder.finish()
        val end = endTurn ?: return output
        return Message(JsonObject(output.fields + ("endTurn" to JsonPrimitive(end))))
    }
}
