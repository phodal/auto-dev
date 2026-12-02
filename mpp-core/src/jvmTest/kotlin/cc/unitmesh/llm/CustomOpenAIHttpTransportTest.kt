package cc.unitmesh.llm

import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.streaming.StreamFrame
import cc.unitmesh.llm.clients.CustomOpenAILLMClient
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

class CustomOpenAIHttpTransportTest {
    @Test
    fun `streaming keeps endpoint and custom headers with Koog Ktor transport`() = runBlocking {
        val observedRequest = AtomicReference<List<String?>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                observedRequest.set(listOf(
                    exchange.requestURI.path,
                    exchange.requestHeaders.getFirst("Authorization"),
                    exchange.requestHeaders.getFirst("X-Test-Tenant"),
                ))
                exchange.requestBody.readBytes()
                val body = listOf(
                    """data: {"id":"c","choices":[{"index":0,"delta":{"content":"he"}}]}""",
                    """data: {"id":"c","choices":[{"index":0,"delta":{"content":"llo"},"finish_reason":"stop"}]}""",
                    """data: {"id":"c","choices":[],"usage":{"prompt_tokens":2,"completion_tokens":3,"total_tokens":5}}""",
                    "data: [DONE]",
                ).joinToString("\n\n", postfix = "\n\n").encodeToByteArray()
                exchange.responseHeaders.set("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.write(body)
            }
        }
        server.start()
        val baseClient = HttpClient(CIO)
        val client = CustomOpenAILLMClient(
            apiKey = "test-token",
            baseUrl = "http://127.0.0.1:${server.address.port}/tenant/v1",
            customHeaders = mapOf("X-Test-Tenant" to "tenant-a"),
            baseClient = baseClient
        )
        try {
            val model = ModelRegistry.createGenericModel(LLMProviderType.CUSTOM_OPENAI_BASE, "test-model")
            val frames = withTimeout(10_000) {
                client.executeStreaming(prompt("stream") { user("say hello") }, model).toList()
            }
            assertEquals(listOf("/tenant/v1/chat/completions", "Bearer test-token", "tenant-a"), observedRequest.get())
            assertEquals("hello", frames.filterIsInstance<StreamFrame.TextDelta>().joinToString("") { it.text })
            val end = frames.filterIsInstance<StreamFrame.End>().single()
            assertEquals("stop", end.finishReason)
            assertEquals(5, end.metaInfo.totalTokensCount)
        } finally {
            client.close()
            baseClient.close()
            server.stop(0)
        }
    }
}
