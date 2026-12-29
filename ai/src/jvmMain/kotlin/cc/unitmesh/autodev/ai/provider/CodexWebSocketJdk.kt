package cc.unitmesh.autodev.ai.provider

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.future.await
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/** JDK 17 transport. A host explicitly lends a session pool to CodexResponses. */
class JdkCodexWebSocketFactory(private val client: HttpClient = HttpClient.newHttpClient()) : CodexWebSocketFactory {
    init {
        require(client.followRedirects() == HttpClient.Redirect.NEVER)
    }

    override fun fingerprint(scope: String): String =
        MessageDigest.getInstance("SHA-256").digest(scope.encodeToByteArray()).toHexString()

    override suspend fun connect(url: String, headers: Map<String, String>): CodexWebSocket =
        suspendCancellableCoroutine { ready ->
            val builder = client.newWebSocketBuilder()
            for ((name, value) in headers) builder.header(name, value)
            val listener = Frames()
            val pending = builder.buildAsync(URI.create(url), listener)
            ready.invokeOnCancellation { pending.cancel(true) }
            pending.whenComplete { socket, failure ->
                if (failure != null) ready.resumeWithException(failure)
                else ready.resume(JdkSocket(socket, listener)) { _, unused, _ -> unused.close("cancelled") }
            }
        }
}

private class JdkSocket(private val socket: WebSocket, private val listener: Frames) : CodexWebSocket {
    override val isOpen: Boolean get() = !socket.isInputClosed && !socket.isOutputClosed

    override suspend fun send(text: String) {
        socket.sendText(text, true).await()
    }

    override suspend fun receive(): String {
        val value = listener.channel.receive()
        socket.request(1)
        return value
    }

    override fun idle() {
        if (listener.channel.tryReceive().isSuccess) socket.abort()
    }

    override fun close(reason: String) {
        listener.channel.cancel()
        if (socket.isOutputClosed) socket.abort()
        else socket.sendClose(WebSocket.NORMAL_CLOSURE, reason)
            .orTimeout(1, TimeUnit.SECONDS).whenComplete { _, _ -> socket.abort() }
    }
}

/** Accept fragmented UTF-8 frames. Request another complete message only after the last was consumed. */
private class Frames : WebSocket.Listener {
    val channel = Channel<String>(1)
    private val text = StringBuilder()
    private val binary = java.io.ByteArrayOutputStream()

    override fun onText(socket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*> {
        text.append(data)
        if (last) {
            channel.trySend(text.toString())
            text.clear()
        } else socket.request(1)
        return CompletableFuture.completedFuture(null)
    }

    override fun onBinary(socket: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage<*> {
        binary.write(ByteArray(data.remaining()).also { data.get(it) })
        if (last) {
            channel.trySend(binary.toByteArray().decodeToString(throwOnInvalidSequence = true))
            binary.reset()
        } else socket.request(1)
        return CompletableFuture.completedFuture(null)
    }

    override fun onError(socket: WebSocket, error: Throwable) {
        channel.close(IllegalStateException("WebSocket failed"))
    }

    override fun onClose(socket: WebSocket, statusCode: Int, reason: String): CompletionStage<*> {
        channel.close(IllegalStateException("WebSocket closed"))
        return CompletableFuture.completedFuture(null)
    }
}
