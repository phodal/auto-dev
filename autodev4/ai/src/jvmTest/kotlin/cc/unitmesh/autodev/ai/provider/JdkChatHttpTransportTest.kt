package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

class JdkChatHttpTransportTest {
    @Test
    fun streamsBeforeResponseClosesAndAbortsAnIdleBody() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val firstDelta = CountDownLatch(1)
        val release = CountDownLatch(1)
        val received = CompletableDeferred<String>()
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.use {
                val body = it.requestBody.bufferedReader().readText()
                if (it.requestMethod != "POST" || it.requestHeaders.containsKey("Authorization")) {
                    it.sendResponseHeaders(400, -1)
                    return@use
                }
                val first = received.complete(body)
                it.responseHeaders.set("Content-Type", "text/event-stream")
                it.sendResponseHeaders(200, 0)
                val out = it.responseBody
                out.write("data: {\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}\n\n".encodeToByteArray())
                out.flush()
                if (first) {
                    if (firstDelta.await(5, TimeUnit.SECONDS)) {
                        out.write("data: {\"choices\":[{\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n".encodeToByteArray())
                    }
                } else {
                    release.await(5, TimeUnit.SECONDS)
                }
            }
        }
        server.start()
        try {
            val model = Model(buildJsonObject {
                put("id", "local")
                put("provider", "loopback")
                put("api", "openai-completions")
                put("baseUrl", "http://127.0.0.1:" + server.address.port + "/v1")
            })
            val request = ModelRequest(model, listOf(Message.user("ping")), AbortSignal())
            val provider = OpenAIChatCompletions(JdkChatHttpTransport())
            withTimeout(10000) {
                val answer = provider.stream(request) { if (it.type == "text_delta") firstDelta.countDown() }
                assertEquals(StopReason.STOP, answer.stopReason)
                assertEquals("hello", answer.text)
                val body = Json.parseToJsonElement(received.await()).jsonObject
                assertEquals("ping", body.objects("messages").single().string("content"))

                val started = CompletableDeferred<Unit>()
                val idle = async {
                    provider.stream(request) { if (it.type == "text_delta") started.complete(Unit) }
                }
                started.await()
                request.signal.abort()
                assertEquals(StopReason.ABORTED, withTimeout(3000) { idle.await() }.stopReason)
            }
        } finally {
            release.countDown()
            server.stop(0)
        }
    }
}
