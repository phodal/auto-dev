@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai.provider

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel

private fun encodeHeaders(headers: Map<String, String>): dynamic {
    val result = js("Object.create(null)")
    for ((name, value) in headers) result[name] = value
    return result
}

/** Browser WebSockets cannot send authorization headers. Never move bearer credentials into a URL. */
private object JsCodexSocketFactory : CodexWebSocketFactory {
    override fun fingerprint(scope: String): String? {
        val runtime = js("globalThis.process")
        if (runtime?.getBuiltinModule == null) return null
        val crypto = runtime.getBuiltinModule("node:crypto") ?: return null
        return crypto.createHash("sha256").update(scope).digest("hex") as String
    }

    override suspend fun connect(url: String, headers: Map<String, String>): CodexWebSocket {
        val runtime = js("globalThis.process")
        check(runtime?.versions?.node != null || runtime?.versions?.bun != null)
        val init = encodeHeaders(headers)
        val socket = try {
            js("new globalThis.WebSocket(url, { headers: init })")
        } catch (_: dynamic) {
            error("Codex WebSocket unavailable")
        }
        val connection = JsCodexSocket(socket)
        try {
            connection.awaitOpen()
            return connection
        } catch (failure: Throwable) {
            connection.close("connect_failed")
            throw failure
        }
    }
}

private class JsCodexSocket(private val socket: dynamic) : CodexWebSocket {
    private val open = CompletableDeferred<Unit>()
    private var frames: Channel<String>? = null
    private var closed = false
    private var failed = false

    private fun disconnect() {
        failed = true
        val cause = IllegalStateException("WebSocket closed")
        open.completeExceptionally(cause)
        frames?.close(cause)
    }

    private val opened: (dynamic) -> Unit = { open.complete(Unit) }
    private val ended: (dynamic) -> Unit = { disconnect() }
    private val message: (dynamic) -> Unit = { event ->
        val data = event.data
        val text: String? = when {
            data is String -> data
            js("data instanceof ArrayBuffer || ArrayBuffer.isView(data)") as Boolean ->
                js("new TextDecoder().decode(data)") as String
            else -> null
        }
        if (text != null) frames?.trySend(text) else disconnect()
    }

    suspend fun awaitOpen() {
        socket.binaryType = "arraybuffer"
        socket.addEventListener("open", opened)
        socket.addEventListener("error", ended)
        socket.addEventListener("close", ended)
        open.await()
        socket.removeEventListener("open", opened)
    }

    override val isOpen: Boolean get() = !closed && !failed && (socket.readyState == null || socket.readyState == 1)

    override suspend fun send(text: String) {
        check(isOpen && frames == null)
        frames = Channel(Channel.UNLIMITED)
        socket.addEventListener("message", message)
        try {
            socket.send(text)
        } catch (_: dynamic) {
            error("WebSocket send failed")
        }
    }

    override suspend fun receive(): String = checkNotNull(frames).receive()

    override fun idle() {
        socket.removeEventListener("message", message)
        frames?.cancel()
        frames = null
    }

    override fun close(reason: String) {
        if (closed) return
        closed = true
        idle()
        socket.removeEventListener("open", opened)
        socket.removeEventListener("error", ended)
        socket.removeEventListener("close", ended)
        try {
            socket.close(1000, reason)
        } catch (_: dynamic) {
            // Some hosts reject close() before their opening handshake completes.
        }
    }
}

internal val codexSocketSessions by lazy { CodexWebSocketSessions(JsCodexSocketFactory) }

private val sessionResourcesKey: dynamic = js("Symbol.for(\"autodev3.sessionResources\")")
private val sdkSocketSessionsKey: dynamic = js("Symbol()")

/** Direct provider calls keep the module pool. SDK calls reuse one private pool stored on the host Map. */
internal fun jsCodexSocketSessions(options: dynamic): CodexWebSocketSessions {
    val bag = if (options == null) undefined else options[sessionResourcesKey]
    if (bag == null || bag === undefined) return codexSocketSessions
    check(bag.closed != true) { "Session has been disposed" }
    val held = bag.get(sdkSocketSessionsKey)
    if (held != null && held !== undefined) return held.sessions.unsafeCast<CodexWebSocketSessions>()
    val sessions = CodexWebSocketSessions(JsCodexSocketFactory)
    val entry: dynamic = js("({})")
    entry.sessions = sessions
    entry.dispose = { sessions.close() }
    bag.set(sdkSocketSessionsKey, entry)
    return sessions
}

@JsExport
fun closeOpenAICodexWebSocketSessions(sessionId: String? = null) = codexSocketSessions.close(sessionId)

@JsExport
fun getOpenAICodexWebSocketDebugStats(sessionId: String): dynamic =
    codexSocketSessions.stats(sessionId)?.let(::providerJson) ?: undefined

@JsExport
fun resetOpenAICodexWebSocketDebugStats(sessionId: String? = null) = codexSocketSessions.resetStats(sessionId)

/** Only the official Codex backend advertises support for zstd on incoming requests. */
@JsExport
fun jsCodexCompressedBody(url: String, body: String): dynamic {
    if (!url.startsWith("https://chatgpt.com/backend-api/")) return undefined
    val runtime = js("globalThis.process")
    if (runtime?.getBuiltinModule == null) return undefined
    return try {
        val zlib = runtime.getBuiltinModule("node:zlib")
        if (zlib?.zstdCompressSync == null) return undefined
        val params = js("({})")
        params[zlib.constants.ZSTD_c_compressionLevel] = 3
        js("new Uint8Array(zlib.zstdCompressSync(body, { params: params }))")
    } catch (_: dynamic) {
        undefined
    }
}
