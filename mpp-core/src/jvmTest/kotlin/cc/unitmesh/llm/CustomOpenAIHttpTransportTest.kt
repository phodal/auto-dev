package cc.unitmesh.llm

import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.prompt.streaming.toMessageResponse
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
import kotlin.test.assertNull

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
            assertEquals("hello", frames.filterIsInstance<StreamFrame.TextComplete>().single().text)
            val end = frames.filterIsInstance<StreamFrame.End>().single()
            assertEquals("stop", end.finishReason)
            assertEquals(5, end.metaInfo.totalTokensCount)
        } finally {
            client.close()
            baseClient.close()
            server.stop(0)
        }
    }
    @Test
    fun `generic models keep their configured provider for executor routing`() {
        val unknownModel = "not-in-the-built-in-model-registry"
        for ((provider, expected) in listOf(
            LLMProviderType.OLLAMA to LLMProvider.Ollama,
            LLMProviderType.DEEPSEEK to LLMProvider.DeepSeek,
            LLMProviderType.CUSTOM_OPENAI_BASE to LLMProvider.OpenAI
        )) {
            assertNull(ModelRegistry.createModel(provider, unknownModel))
            assertEquals(expected, ModelRegistry.createGenericModel(provider, unknownModel).provider)
        }
    }

    @Test
    fun `interleaved SSE deltas and parameterless tools survive Koog response conversion`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                exchange.requestBody.readBytes()
                val body = listOf(
                    """data: {"id":"c","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_a","type":"function","function":{"name":"lookup","arguments":"{\"q\":"}}]}}]}""",
                    """data: {"id":"c","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"id":"call_b","type":"function","function":{"name":"count","arguments":"{\"n\":"}}]}}]}""",
                    """data: {"id":"c","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"x\"}"}}]}}]}""",
                    """data: {"id":"c","choices":[{"index":0,"delta":{"tool_calls":[{"index":1,"function":{"arguments":"2}"}}]}}]}""",
                    """data: {"id":"c","choices":[{"index":0,"delta":{"tool_calls":[{"index":2,"id":"call_c","type":"function","function":{"name":"status"}},{"index":3,"id":"call_d","type":"function","function":{"name":"health","arguments":" "}}]},"finish_reason":"tool_calls"}]}""",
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
            apiKey = "test-token", baseUrl = "http://127.0.0.1:${server.address.port}", baseClient = baseClient
        )
        try {
            val model = ModelRegistry.createGenericModel(LLMProviderType.CUSTOM_OPENAI_BASE, "test-model")
            val frames = withTimeout(10_000) {
                client.executeStreaming(prompt("tools") { user("look up and count") }, model).toList()
            }
            val deltas = frames.filterIsInstance<StreamFrame.ToolCallDelta>()
            assertEquals(listOf(0, 1, 0, 1, 2, 3), deltas.map { it.index })
            assertEquals(listOf(null, " "), deltas.takeLast(2).map { it.content })
            assertEquals(listOf(
                StreamFrame.ToolCallComplete("call_a", "lookup", """{"q":"x"}""", 0),
                StreamFrame.ToolCallComplete("call_b", "count", """{"n":2}""", 1),
                StreamFrame.ToolCallComplete("call_c", "status", "{}", 2),
                StreamFrame.ToolCallComplete("call_d", "health", "{}", 3),
            ), frames.drop(deltas.size).dropLast(1))
            val calls = frames.toMessageResponse().parts.filterIsInstance<MessagePart.Tool.Call>()
            assertEquals(listOf("lookup", "count", "status", "health"), calls.map { it.tool })
            assertEquals(listOf("{}", "{}"), calls.takeLast(2).map { it.args })
            val end = frames.filterIsInstance<StreamFrame.End>().single()
            assertEquals("tool_calls", end.finishReason)
            assertEquals(5, end.metaInfo.totalTokensCount)
        } finally {
            client.close()
            baseClient.close()
            server.stop(0)
        }
    }
}
