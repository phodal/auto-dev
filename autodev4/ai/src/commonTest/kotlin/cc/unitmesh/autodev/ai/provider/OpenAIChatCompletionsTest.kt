package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class OpenAIChatCompletionsTest {
    private val model = Model(buildJsonObject {
        put("id", "chat")
        put("provider", "fixture")
        put("api", "openai-completions")
        put("baseUrl", "https://example.invalid/v1/")
        putJsonObject("headers") { put("X-Client", "default") }
    })
    private val request = ModelRequest(model, listOf(Message.user("hello")), AbortSignal())
    private val stop = """data: {"choices":[{"finish_reason":"stop"}]}"""
    private val first = """data: {"choices":[{"delta":{"content":"a"}}]}"""

    private fun fixture(vararg events: String) = OpenAIChatCompletions(ChatHttpTransport { _, receive ->
        receive(200, events.asFlow().map { (it + "\n\n").encodeToByteArray() })
    })

    @Test
    fun projectsOnlyModelContentAndCurrentTools() = runTest {
        val schema = buildJsonObject { put("type", "object") }
        val tool = ToolDeclaration("lookup", "Search", schema)
        val initial = Transcript.initial("Rules", listOf(tool.copy(name = "old")))!!
        val state = Message(buildJsonObject {
            put("role", "system")
            put("content", "More")
            putJsonObject("sections") { put("env", "local") }
        })
        val call = ToolCall("call1", "lookup", buildJsonObject { put("q", "hello") })
        val history = listOf(initial) + Transcript.declare(listOf(initial), listOf(state), listOf(tool)) + listOf(
            Message.user("hello"),
            Message.assistant(model, listOf(call.fields), StopReason.TOOL_USE),
            Message(buildJsonObject {
                put("role", "toolResult")
                put("toolCallId", call.id)
                put("details", "private")
                putJsonArray("content") { add(textBlock("found")) }
            })
        )
        val options = buildJsonObject {
            put("temperature", 0.3)
            put("maxTokens", 42)
            put("apiKey", "fixture-only")
            putJsonObject("headers") { put("x-client", "custom") }
        }
        lateinit var wire: ChatHttpRequest
        val provider = OpenAIChatCompletions(ChatHttpTransport { http, receive ->
            wire = http
            receive(200, flowOf(stop.encodeToByteArray()))
        })
        val reply = provider.stream(request.copy(messages = history, options = options)) {}
        assertEquals(StopReason.STOP, reply.stopReason)
        assertEquals("https://example.invalid/v1/chat/completions", wire.url)
        assertEquals("custom", wire.headers["x-client"])
        assertTrue(wire.headers["authorization"] == "Bearer fixture-only")
        assertFalse("fixture-only" in wire.body || "fixture-only" in wire.toString() || "private" in wire.body)
        val body = Json.parseToJsonElement(wire.body).jsonObject
        assertEquals("chat", body.string("model"))
        assertEquals(JsonPrimitive(true), body["stream"])
        assertEquals(JsonPrimitive(42), body["max_completion_tokens"])
        assertEquals(JsonPrimitive(0.3), body["temperature"])
        assertEquals(tool.toJson(), body.objects("tools").single()["function"])
        val messages = body.objects("messages")
        assertEquals(listOf("system", "user", "assistant", "tool"), messages.map { it.string("role") })
        assertEquals("Rules\n\nMore\n\nlocal", messages[0].string("content"))
        assertEquals("hello", messages[1].string("content"))
        val sent = messages[2].objects("tool_calls").single()
        assertEquals(call.arguments.toString(), sent.getValue("function").jsonObject.string("arguments"))
        assertEquals("call1", messages[3].string("tool_call_id"))
        assertEquals("found", messages[3].string("content"))
    }

    @Test
    fun readsSplitUtf8MultilineDataAndInterleavedCalls() = runTest {
        val events = listOf(
            ": ping",
            "data: {\"choices\":\r\ndata: [{\"delta\":{\"content\":\"\u4e2d\"}}]}",
            first,
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"x","function":{"name":"run","arguments":"{\"n\":"}},{"index":1,"id":"y","function":{"name":"read","arguments":"{"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"arguments":"}"}},{"index":0,"function":{"arguments":"2}"}}]},"finish_reason":"tool_calls"}]}""",
            """data: {"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5,"prompt_tokens_details":{"cached_tokens":3}}}""",
            "data: [DONE]"
        )
        val bytes = (events.joinToString("\r\n\r\n") + "\r\n\r\n").encodeToByteArray()
        val provider = OpenAIChatCompletions(ChatHttpTransport { _, receive ->
            receive(200, flow {
                for (byte in bytes) emit(byteArrayOf(byte))
                fail("Read past [DONE]")
            })
        })
        val frames = mutableListOf<AssistantFrame>()
        val answer = provider.stream(request) { frames.add(it) }
        assertEquals(StopReason.TOOL_USE, answer.stopReason)
        assertEquals("\u4e2da", answer.text)
        assertEquals(listOf("x", "y"), answer.calls.map { it.id })
        assertEquals("2", answer.calls.first().arguments.string("n"))
        assertEquals(JsonObject(emptyMap()), answer.calls.last().arguments)
        assertEquals(listOf(
            "start", "text_start", "text_delta", "text_delta", "toolcall_start", "toolcall_delta",
            "toolcall_start", "toolcall_delta", "toolcall_delta", "toolcall_delta",
            "text_end", "toolcall_end", "toolcall_end"
        ), frames.map { it.type })
        assertEquals("\u4e2d", frames[2].partial.text)
        val deltas = frames.filter { it.type == "toolcall_delta" }
        assertEquals(listOf("1", "2", "2", "1"), deltas.map { it.fields.string("contentIndex") })
        assertEquals("2}", deltas.last().fields.string("delta"))
        assertEquals(answer.calls.first().fields, frames[11].fields["toolCall"])
        val usage = answer.fields.getValue("usage").jsonObject
        assertEquals("7", usage.string("input"))
        assertEquals("3", usage.string("cacheRead"))
        assertEquals("15", usage.string("totalTokens"))
    }

    @Test
    fun distinguishesLengthInvalidArgumentsAndIncompleteStreams() = runTest {
        val call = """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"x","function":{"name":"run","arguments":"{"}}]}}]}"""
        val truncated = fixture(call, """data: {"choices":[{"finish_reason":"length"}]}""").stream(request) {}
        assertEquals(StopReason.LENGTH, truncated.stopReason)
        assertEquals("x", truncated.calls.single().id)
        val invalid = fixture(call, """data: {"choices":[{"finish_reason":"tool_calls"}]}""").stream(request) {}
        assertNotNull(invalid.calls.single().fields.string("argumentsError"))
        val incomplete = fixture(first, "data: [DONE]").stream(request) {}
        assertEquals(StopReason.ERROR, incomplete.stopReason)
        assertEquals("a", incomplete.text)
    }

    @Test
    fun sanitizesFailuresAndPropagatesConsumerExceptions() = runTest {
        val rejected = OpenAIChatCompletions(ChatHttpTransport { _, receive ->
            receive(401, flow { fail("HTTP error body must not be read") })
        })
        val broken = OpenAIChatCompletions(ChatHttpTransport { _, _ -> error("private") })
        for (provider in listOf(rejected, broken, fixture("""data: {"error":{"message":"private"}}"""), fixture("data: private"))) {
            val result = provider.stream(request) {}
            assertEquals(StopReason.ERROR, result.stopReason)
            assertFalse("private" in result.fields.toString())
        }
        assertFailsWith<IllegalStateException> {
            fixture(first, stop).stream(request) { error("consumer failed") }
        }
    }

    @Test
    fun abortInterruptsStalledReadAndCallerCancellationPropagates() = runTest {
        val reading = ChannelMarker()
        val stalled = OpenAIChatCompletions(ChatHttpTransport { _, receive ->
            receive(200, flow {
                emit((first + "\n\n").encodeToByteArray())
                reading.entered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    reading.closed.complete(Unit)
                }
            })
        })
        val pending = async { stalled.stream(request) {} }
        reading.entered.await()
        request.signal.abort()
        val answer = pending.await()
        assertEquals(StopReason.ABORTED, answer.stopReason)
        assertEquals("a", answer.text)
        assertTrue(reading.closed.isCompleted)
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            stalled.stream(request.copy(signal = AbortSignal())) {}
        }
        cancelled.cancel()
        assertFailsWith<CancellationException> { cancelled.await() }
    }

    private class ChannelMarker {
        val entered = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
    }
}
