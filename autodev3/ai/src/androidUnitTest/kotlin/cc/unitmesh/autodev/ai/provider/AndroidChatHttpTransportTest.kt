package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.*
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.test.*

class AndroidChatHttpTransportTest {
    private val transport = AndroidChatHttpTransport()
    private val provider = OpenAIChatCompletions(transport)
    private val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n"
    private val delta = "data: {\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}\n\n"

    @Test
    fun streamsBeforeEofAndStopsAtDone() = loopback { server, request ->
        val received = CompletableDeferred<Unit>()
        val answer = async {
            provider.stream(request) { if (it.type == "text_delta") received.complete(Unit) }
        }
        server.accept().use { peer ->
            peer.readPost()
            peer.send(headers + delta)
            received.await()
            peer.send("data: {\"choices\":[{\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
            val message = answer.await()
            assertEquals(StopReason.STOP, message.stopReason)
            assertEquals("hello", message.text)
            assertEquals(-1, peer.getInputStream().read())
        }
    }

    @Test
    fun cancelsBeforeHeaders() = loopback { server, request ->
        val call = launch {
            transport.post(request.chatRequest()) { _, _ -> fail("Unexpected response") }
        }
        server.accept().use { peer ->
            peer.readPost()
            withTimeout(3000) { call.cancelAndJoin() }
            assertEquals(-1, peer.getInputStream().read())
        }
    }

    @Test
    fun abortsWhileWaitingForMoreBodyBytes() = loopback { server, request ->
        val received = CompletableDeferred<Unit>()
        val answer = async {
            provider.stream(request) { if (it.type == "text_delta") received.complete(Unit) }
        }
        server.accept().use { peer ->
            peer.readPost()
            peer.send(headers + delta)
            received.await()
            request.signal.abort()
            val message = withTimeout(3000) { answer.await() }
            assertEquals(StopReason.ABORTED, message.stopReason)
            assertEquals("hello", message.text)
            assertEquals(-1, peer.getInputStream().read())
        }
    }

    @Test
    fun reportsRedirectOnceWithoutFollowingOrExposingBody() = loopback { server, request ->
        val statuses = mutableListOf<Int>()
        val call = async {
            transport.post(request.chatRequest()) { status, body ->
                statuses.add(status)
                body.collect { fail("Unexpected redirect body") }
            }
        }
        server.accept().use { peer ->
            peer.readPost()
            val location = "http://127.0.0.1:${server.localPort}/redirect"
            peer.send("HTTP/1.1 307 Temporary Redirect\r\nLocation: $location\r\nContent-Length: 6\r\n\r\nsecret")
        }
        call.await()
        assertEquals(listOf(307), statuses)
        server.soTimeout = 250
        assertFailsWith<SocketTimeoutException> { server.accept().use { fail("Redirect followed") } }
    }

    @Test
    fun hidesErrorBodyAndReason() = loopback { server, request ->
        val answer = async { provider.stream(request) {} }
        server.accept().use { peer ->
            peer.readPost()
            peer.send("HTTP/1.1 429 private\r\nContent-Length: 6\r\n\r\nsecret")
        }
        val message = answer.await()
        assertEquals(StopReason.ERROR, message.stopReason)
        assertEquals("Chat completion HTTP 429", message.fields.string("errorMessage"))
        assertEquals("", message.text)
    }

    @Test
    fun hidesNativeErrors() = runBlocking {
        val request = ChatHttpRequest("http://127.0.0.1:secret/", emptyMap(), "{}")
        val error = assertFailsWith<IOException> {
            transport.post(request) { _, _ -> fail("Unexpected response") }
        }
        assertFalse("secret" in error.toString())
        assertNull(error.cause)
    }

    private fun loopback(test: suspend CoroutineScope.(ServerSocket, ModelRequest) -> Unit) = runBlocking(Dispatchers.IO) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val model = Model(buildJsonObject {
                put("id", "chat")
                put("baseUrl", "http://127.0.0.1:${server.localPort}/v1")
            })
            val options = buildJsonObject { put("apiKey", "fixture-only") }
            val request = ModelRequest(model, listOf(Message.user("ping")), AbortSignal(), options = options)
            withTimeout(10000) { test(server, request) }
        }
    }

    private fun Socket.readPost() {
        soTimeout = 5000
        val reader = getInputStream().bufferedReader(Charsets.ISO_8859_1)
        assertEquals("POST /v1/chat/completions HTTP/1.1", reader.readLine())
        val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }
            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        assertEquals("Bearer fixture-only", headers["authorization"])
        val bytes = ByteArray(headers.getValue("content-length").toInt()) { reader.read().toByte() }
        val body = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        assertEquals("ping", body.objects("messages").single().string("content"))
    }

    private fun Socket.send(text: String) {
        getOutputStream().write(text.encodeToByteArray())
    }
}
