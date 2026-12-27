package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class MistralConversationsTest {
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
    private val model = Model(json("""{
        "id":"magistral","provider":"fixture","api":"mistral-conversations",
        "baseUrl":"https://example.invalid/v1/","maxTokens":8192,"reasoning":true,"input":["text","image"],
        "cost":{"input":4,"output":10,"cacheRead":1,"cacheWrite":0}
    }"""))
    private val request = ModelRequest(
        model, listOf(Message.user("ask")), AbortSignal(), sessionId = "session",
        options = json("""{"apiKey":"fixture-key","timeoutMs":50}""")
    )
    private fun bytes(vararg events: String) = events.joinToString("") { "data: $it\n\n" }.encodeToByteArray()
    private fun fixture(vararg events: String) = MistralConversations(ChatHttpTransport { _, receive ->
        receive(200, flowOf(bytes(*events)))
    })
    private val finish = """{"choices":[{"delta":{},"finish_reason":"stop"}]}"""
    private val text = """{"choices":[{"delta":{"content":"answer"}}]}"""
    private val thought = """{"choices":[{"delta":{"content":[{"type":"thinking","thinking":[{"text":"why"}]}]}}]}"""

    @Test
    fun sendsOnlyPublicReplayDataAndPairsNormalizedForeignCallIds() = runTest {
        val other = Model("other", "elsewhere", "openai-responses")
        val calls = listOf("abc-123456", "abc_123456").map { ToolCall(it, "lookup", json("""{"value":1}""")) }
        val history = listOf(
            Transcript.initial("Rules", listOf(ToolDeclaration("lookup", "Lookup", json("""{"type":"object"}"""))))!!,
            Message.user("check"), Message.assistant(other, calls.map { it.fields }, StopReason.TOOL_USE)
        ) + calls.map {
            Message(json("""{"role":"toolResult","toolCallId":"${it.id}","toolName":"lookup","isError":true,
                "content":[{"type":"text","text":"missing"}],"details":"not for provider"}"""))
        }
        val updated = request.copy(messages = history, thinkingLevel = "medium")
        val wire = updated.mistralRequest(simple = true)
        assertEquals("https://example.invalid/v1/chat/completions", wire.url)
        assertEquals("Bearer fixture-key", wire.headers["authorization"])
        assertEquals("AutoDev/3", wire.headers["user-agent"])
        assertEquals("session", wire.headers["x-affinity"])
        assertFalse("fixture-key" in wire.toString() || "fixture-key" in wire.body || "not for provider" in wire.body)
        val payload = json(wire.body)
        assertEquals("reasoning", payload.string("prompt_mode"))
        assertEquals("session", payload.string("prompt_cache_key"))
        assertEquals("false", payload.objects("tools").single().getValue("function").jsonObject.string("strict"))
        val messages = payload.objects("messages")
        val projected = messages[2].objects("tool_calls").map { it.string("id") }
        assertEquals("abc123456", projected.first())
        assertEquals(2, projected.distinct().size)
        assertTrue(projected.all { it != null && Regex("[A-Za-z0-9]{9}").matches(it) })
        assertEquals(projected, messages.drop(3).map { it.string("tool_call_id") })
        assertEquals("[tool error] missing", messages.last().objects("content").single().string("text"))
        assertEquals(wire.body, updated.mistralRequest(simple = true).body)
    }

    @Test
    fun respectsReasoningMapAndPerRequestCacheSuppression() = runTest {
        val map = json("""{"off":"none","low":null,"minimal":null,"medium":null,"high":"high"}""")
        val mapped = Model(JsonObject(model.fields + ("thinkingLevelMap" to map)))
        val options = JsonObject(request.options + json("""{"cacheRetention":"none","maxTokens":1200}"""))
        val disabled = request.copy(model = mapped, options = options)
        val wire = disabled.mistralRequest(true)
        assertNull(wire.headers["x-affinity"])
        assertNull(json(wire.body)["prompt_cache_key"])
        assertEquals("none", json(wire.body).string("reasoning_effort"))
        val enabled = json(disabled.copy(thinkingLevel = "low").mistralRequest(true).body)
        assertEquals("high", enabled.string("reasoning_effort"))
        assertEquals("1200", enabled.string("max_tokens"))
        assertNull(enabled["prompt_mode"])
    }

    @Test
    fun mergesOnlyAdjacentContentAndKeepsToolBuffersPerIndex() = runTest {
        val frames = mutableListOf<AssistantFrame>()
        val answer = fixture(
            thought, """{"choices":[{"delta":{"content":""}}]}""", thought, text,
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"null","function":{"name":"a","arguments":"{\"v\":"}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":1,"id":"abcdefghi","function":{"name":"b","arguments":{"v":2}}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"","arguments":"1}"}}]},"finish_reason":"tool_calls"}]}""",
            """{"choices":[],"usage":{"prompt_tokens":10,"completion_tokens":5,"num_cached_tokens":3}}""", "[DONE]",
        ).stream(request) { frames.add(it) }
        assertEquals(StopReason.TOOL_USE, answer.stopReason)
        assertEquals("tool_calls", answer.fields.string("rawStopReason"))
        assertEquals("whywhy", answer.fields.objects("content").first().string("thinking"))
        assertEquals("answer", answer.text)
        assertEquals(listOf("1", "2"), answer.calls.map { it.arguments.string("v") })
        assertEquals("toolcall0", answer.calls.first().id)
        assertEquals(listOf(
            "start", "thinking_start", "thinking_delta", "thinking_delta", "thinking_end",
            "text_start", "text_delta", "text_end", "toolcall_start", "toolcall_delta",
            "toolcall_start", "toolcall_delta", "toolcall_delta", "toolcall_end", "toolcall_end"
        ), frames.map { it.type })
        assertEquals("why", frames[2].partial.fields.objects("content").single().string("thinking"))
        val usage = answer.fields.getValue("usage").jsonObject
        assertEquals("7", usage.string("input"))
        assertEquals("15", usage.string("totalTokens"))
        assertEquals(81.0 / 1_000_000, usage.getValue("cost").jsonObject.getValue("total").jsonPrimitive.double, 1e-12)
    }

    @Test
    fun timeoutStopsOnlyTheWaitForHeaders() = runTest {
        val timeout = MistralConversations(ChatHttpTransport { _, _ -> awaitCancellation() })
        val result = timeout.stream(request) {}
        assertEquals(StopReason.ERROR, result.stopReason)
        assertEquals("Mistral response headers timed out after 50ms", result.fields.string("errorMessage"))
        assertTrue(isRetryableAssistantError(result))
        val active = MistralConversations(ChatHttpTransport { _, receive ->
            receive(200, flow {
                emit(bytes(thought))
                delay(500)
                emit(bytes(text, finish, "[DONE]"))
            })
        })
        assertEquals(StopReason.STOP, active.stream(request) {}.stopReason)
    }

    @Test
    fun abortClosesIdleBodyAndConsumerFailuresPropagate() = runTest {
        val entered = CompletableDeferred<Unit>()
        var closed = false
        val active = MistralConversations(ChatHttpTransport { _, receive ->
            receive(200, flow {
                emit(bytes(text))
                entered.complete(Unit)
                try { awaitCancellation() } finally { closed = true }
            })
        })
        val pending = async { active.stream(request) {} }
        entered.await()
        request.signal.abort()
        assertEquals(StopReason.ABORTED, pending.await().stopReason)
        assertTrue(closed)
        assertFailsWith<IllegalStateException> {
            fixture(finish).stream(request.copy(signal = AbortSignal())) { error("consumer") }
        }
    }

    @Test
    fun rejectsInvalidStreamsAndWithholdsSensitiveErrors() = runTest {
        val denied = MistralConversations(ChatHttpTransport { _, receive ->
            receive(403, flowOf("""{"message":"bad key fixture-key","internal":"secret"}""".encodeToByteArray()))
        })
        val never = MistralConversations(ChatHttpTransport { _, _ -> fail("Missing auth") })
        assertEquals(StopReason.ERROR, never.stream(request.copy(options = json("{}"))) {}.stopReason)
        for (provider in listOf(denied, fixture(text, "[DONE]"), fixture("""{"error":"secret"}"""),
            fixture("""{"choices":[{"delta":{},"finish_reason":"error"}]}"""))) {
            val failed = provider.stream(request) {}
            assertEquals(StopReason.ERROR, failed.stopReason)
            assertFalse("fixture-key" in failed.fields.toString() || "secret" in failed.fields.toString())
        }
        val short = fixture(text, """{"choices":[{"delta":{},"finish_reason":"model_length"}]}""").stream(request) {}
        assertEquals(StopReason.LENGTH, short.stopReason)
        assertEquals("answer", short.text)
    }
}
