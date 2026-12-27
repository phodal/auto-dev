package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

class ProxyHttpTest {
    @Test
    fun defaultTransportSettlesAtTheTerminalLineAndCancelsAnIdleResponse() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        server.createContext("/prefix/api/stream") { exchange ->
            exchange.use {
                val body = it.requestBody.bufferedReader().use { reader -> reader.readText() }
                if (it.requestMethod != "POST" || it.requestHeaders.getFirst("Authorization") != "Bearer fixture" ||
                    "fixture" in body || !"application/json".equals(it.requestHeaders.getFirst("Content-Type"), true)
                ) {
                    it.sendResponseHeaders(400, -1)
                    return@use
                }
                val options = Json.parseToJsonElement(body).jsonObject.getValue("options").jsonObject
                val terminal = options.string("sessionId") == "first"
                it.responseHeaders.add("Content-Type", "text/event-stream")
                it.sendResponseHeaders(200, 0)
                val frames = buildString {
                    appendLine("""data: {"type":"start"}""")
                    appendLine("""data: {"type":"text_start","contentIndex":0}""")
                    appendLine("""data: {"type":"text_delta","contentIndex":0,"delta":"ping"}""")
                    if (terminal) {
                        appendLine("""data: {"type":"text_end","contentIndex":0}""")
                        appendLine("""data: {"type":"done","reason":"stop","usage":{"totalTokens":1}}""")
                    }
                }
                it.responseBody.write(frames.encodeToByteArray())
                it.responseBody.flush()
                // The client has to finish without a remote EOF in either scenario.
                (if (terminal) releaseFirst else releaseSecond).await(15, TimeUnit.SECONDS)
            }
        }
        server.start()
        try {
            val stream = ProxyStream("http://127.0.0.1:${server.address.port}/prefix/", "fixture")
            val request = ModelRequest(Model("m", "provider", "api"), listOf(Message.user("hello")), AbortSignal())
            withTimeout(10_000) {
                val answer = stream.stream(request.copy(sessionId = "first")) {}
                assertEquals(StopReason.STOP, answer.stopReason)
                assertEquals("ping", answer.text)
                releaseFirst.countDown()

                val seen = CompletableDeferred<Unit>()
                val idle = async {
                    stream.stream(request.copy(sessionId = "second")) { if (it.type == "text_delta") seen.complete(Unit) }
                }
                seen.await()
                request.signal.abort()
                val cancelled = idle.await()
                assertEquals(StopReason.ABORTED, cancelled.stopReason)
                assertEquals("ping", cancelled.text)
            }
        } finally {
            releaseFirst.countDown()
            releaseSecond.countDown()
            server.stop(0)
        }
    }
}
