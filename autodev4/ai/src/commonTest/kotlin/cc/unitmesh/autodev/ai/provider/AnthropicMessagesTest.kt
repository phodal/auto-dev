package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class AnthropicMessagesTest {
    private fun json(source: String) = Json.parseToJsonElement(source).jsonObject
    private val model = Model(json("""{
        "api":"anthropic-messages","provider":"fixture","id":"claude-test",
        "baseUrl":"https://api.invalid/v1/","reasoning":true,"maxTokens":32768,
        "input":["text","image"],"headers":{"X-Host":"old"},
        "cost":{"input":5,"output":10,"cacheRead":1,"cacheWrite":6.25}
    }"""))
    private val request = ModelRequest(model, listOf(Message.user("hi")), AbortSignal(), options = json("""{
        "apiKey":"fixture-key","headers":{"x-host":"new"},"temperature":0.2,"maxTokens":2048
    }"""))
    private val start = """{"type":"message_start","message":{"id":"reply","usage":{"input_tokens":20,"cache_read_input_tokens":4}}}"""
    private val text = """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"part"}}"""
    private val call = """{"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"a","name":"lookup","input":{}}}"""
    private val stop = """{"type":"message_stop"}"""
    private fun end(index: Int) = """{"type":"content_block_stop","index":$index}"""
    private fun reason(name: String) = """{"type":"message_delta","delta":{"stop_reason":"$name"}}"""
    private fun bytes(vararg data: String) = data.joinToString("") { "data: $it\r\n\r\n" }.encodeToByteArray()
    private fun fixture(vararg data: String) = AnthropicMessages(ChatHttpTransport { _, receive ->
        receive(200, flowOf(bytes(*data)))
    })

    private suspend fun capture(input: ModelRequest): ChatHttpRequest {
        lateinit var wire: ChatHttpRequest
        val provider = AnthropicMessages(ChatHttpTransport { http, receive ->
            wire = http
            receive(200, flowOf(bytes(start, reason("end_turn"), stop)))
        })
        assertEquals(StopReason.STOP, provider.stream(input) {}.stopReason)
        return wire
    }

    @Test
    fun mapsAuthCacheAndBudgetWithoutForwardingHostData() = runTest {
        val declaration = ToolDeclaration("lookup", "Find", json("""{"type":"object"}"""))
        val system = Transcript.initial("Instructions", listOf(declaration))!!
        val history = listOf(system, Message.user("go"))
        val options = JsonObject(request.options + json("""{
            "cacheRetention":"long","toolChoice":"any","metadata":{"user_id":"u","private":"ignored"}
        }"""))
        val wire = capture(request.copy(messages = history, options = options, thinkingLevel = "low"))
        assertEquals("https://api.invalid/v1/messages", wire.url)
        assertEquals("2023-06-01", wire.headers["anthropic-version"])
        assertEquals("fixture-key", wire.headers["x-api-key"])
        assertEquals("new", wire.headers["x-host"])
        assertNull(wire.headers["authorization"])
        assertTrue("interleaved-thinking" in wire.headers.getValue("anthropic-beta"))
        assertFalse("fixture-key" in wire.body || "fixture-key" in wire.toString() || "private" in wire.body)
        val body = json(wire.body)
        assertEquals("true", body.string("stream"))
        assertEquals("4096", body.string("max_tokens"))
        assertEquals("2048", body.getValue("thinking").jsonObject.string("budget_tokens"))
        assertNull(body["temperature"])
        assertEquals("any", body.getValue("tool_choice").jsonObject.string("type"))
        assertEquals("u", body.getValue("metadata").jsonObject.string("user_id"))
        for (item in listOf(body.objects("system").single(), body.objects("tools").single(),
            body.objects("messages").single().objects("content").single())) {
            assertEquals("1h", item.getValue("cache_control").jsonObject.string("ttl"))
        }
        val off = json(capture(request).body)
        assertEquals("disabled", off.getValue("thinking").jsonObject.string("type"))
        assertEquals("0.2", off.string("temperature"))
    }

    @Test
    fun replaysSignedAndRedactedBlocksAndKeepsForeignCallsPaired() = runTest {
        val signed = json("""{"type":"thinking","thinking":"","thinkingSignature":"proof"}""")
        val hidden = json("""{"type":"thinking","thinking":"secret","thinkingSignature":"cipher","redacted":true}""")
        val other = Model("other", "other", "openai-responses")
        val call = ToolCall("a|item/id", "lookup", json("""{"n":1}"""))
        val history = listOf(
            Message.user("one"), Message.assistant(model, listOf(signed, hidden)), Message.user("two"),
            Message.assistant(other, listOf(signed, call.fields), StopReason.TOOL_USE),
            Message(json("""{"role":"toolResult","toolCallId":"a|item/id","content":[{"type":"text","text":"ok"}]}"""))
        )
        val wire = capture(request.copy(messages = history))
        assertFalse("secret" in wire.body)
        val messages = json(wire.body).objects("messages")
        val thinking = messages[1].objects("content")
        assertEquals("proof", thinking.first().string("signature"))
        assertEquals("redacted_thinking", thinking.last().string("type"))
        assertEquals("cipher", thinking.last().string("data"))
        assertEquals("a_item_id", messages[3].objects("content").single().string("id"))
        assertEquals("a_item_id", messages[4].objects("content").single().string("tool_use_id"))
        assertEquals("a|item/id", history[3].calls.single().id)
    }

    @Test
    fun preservesInlineToolUpdatesOnlyForCapableModels() = runTest {
        val current = ToolDeclaration("lookup", "old", json("""{"type":"object"}"""))
        val revised = current.copy(description = "new")
        val initial = Transcript.initial("Rules", listOf(current))!!
        val update = Transcript.declare(listOf(initial), emptyList(), listOf(revised)).single()
        val history = listOf(initial, Message.user("before"), update, Message.user("after"))
        val compat = json("""{"supportsMidConvoSystemMessages":true,"supportsMidConvoToolChanges":true}""")
        val native = Model(JsonObject(model.fields + ("compat" to compat)))
        val wire = capture(request.copy(model = native, messages = history))
        assertTrue("inline-tools" in wire.headers.getValue("anthropic-beta"))
        val body = json(wire.body)
        assertEquals("old", body.objects("tools").first().string("description"))
        assertEquals("true", body.objects("tools").last().string("defer_loading"))
        val change = body.objects("messages").last().objects("content").single()
        assertEquals("tool_addition", change.string("type"))
        val definition = change.getValue("tool").jsonObject.getValue("definition").jsonObject
        assertEquals("new", definition.string("description"))
        assertNull(definition["cache_control"])
        assertNotNull(change["cache_control"])
        val folded = json(capture(request.copy(messages = history)).body)
        assertEquals("new", folded.objects("tools").single().string("description"))
        assertTrue(folded.objects("messages").none { it.string("role") == "system" })
    }

    @Test
    fun readsByteSplitsAndIndexedToolsAndStopsWithoutEof() = runTest {
        val payload = bytes(
            start, """{"type":"ping"}""", text,
            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"${"\u4e2d"}"}}""", end(0),
            """{"type":"content_block_start","index":1,"content_block":{"type":"thinking","signature":"s"}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"thinking_delta","thinking":"plan"}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"signature_delta","signature":"ig"}}""", end(1),
            call,
            """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"q\":"}}""",
            """{"type":"content_block_start","index":5,"content_block":{"type":"tool_use","id":"b","name":"read","input":{"v":3}}}""",
            end(5),
            """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"2}"}}""",
            end(2),
            """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"input_tokens":null,"output_tokens":9,
                "output_tokens_details":{"thinking_tokens":2},"cache_creation_input_tokens":5,"cache_creation":{"ephemeral_1h_input_tokens":3}}}""".replace("\n", ""),
            stop,
        )
        val frames = mutableListOf<AssistantFrame>()
        val provider = AnthropicMessages(ChatHttpTransport { _, receive ->
            receive(200, flow {
                for (byte in payload) emit(byteArrayOf(byte))
                fail("Read past message_stop")
            })
        })
        val answer = provider.stream(request) { frames.add(it) }
        assertEquals(StopReason.TOOL_USE, answer.stopReason)
        assertEquals("part\u4e2d", answer.text)
        assertEquals("reply", answer.fields.string("responseId"))
        assertEquals("sig", answer.fields.objects("content")[1].string("thinkingSignature"))
        assertEquals(listOf("a", "b"), answer.calls.map { it.id })
        assertEquals("2", answer.calls[0].arguments.string("q"))
        assertEquals("3", answer.calls[1].arguments.string("v"))
        assertEquals(listOf(
            "start", "text_start", "text_delta", "text_end", "thinking_start", "thinking_delta", "thinking_end",
            "toolcall_start", "toolcall_delta", "toolcall_start", "toolcall_end", "toolcall_delta", "toolcall_end"
        ), frames.map { it.type })
        assertEquals("part", frames[1].partial.text)
        assertEquals("3", frames[10].fields.string("contentIndex"))
        assertEquals(answer.calls.first().fields, frames.last().fields["toolCall"])
        val usage = answer.fields.getValue("usage").jsonObject
        assertEquals("38", usage.string("totalTokens"))
        assertEquals("2", usage.string("reasoning"))
        assertEquals("3", usage.string("cacheWrite1h"))
        assertEquals(42.5 / 1_000_000, usage.getValue("cost").jsonObject.getValue("cacheWrite").jsonPrimitive.double, 1e-12)
    }

    @Test
    fun incompleteOrInvalidStreamsNeverReportSuccess() = runTest {
        for (provider in listOf(
            fixture(start, stop),
            fixture(start, text, reason("end_turn"), stop),
            fixture(start, reason("tool_use"), stop),
            fixture(start, call, end(2), call, end(2), reason("tool_use"), stop),
            fixture(start, call, end(2), end(2), reason("tool_use"), stop),
            fixture(start, """{"type":"error","error":{"message":"fixture-key"}}"""),
            fixture(start, "{"),
            AnthropicMessages(ChatHttpTransport { _, receive -> receive(401, flow { fail("Unexpected error body read") }) }),
            AnthropicMessages(ChatHttpTransport { _, _ -> error("fixture-key") }),
        )) {
            val result = provider.stream(request) {}
            assertEquals(StopReason.ERROR, result.stopReason)
            assertFalse("fixture-key" in result.fields.toString())
        }
        val interrupted = fixture(start, text, end(0), reason("end_turn")).stream(request) {}
        assertTrue(isRetryableAssistantError(interrupted))
        assertEquals("part", interrupted.text)
        val short = fixture(start, text, end(0), reason("max_tokens"), stop).stream(request) {}
        assertEquals(StopReason.LENGTH, short.stopReason)
        assertEquals("part", short.text)
        assertFailsWith<IllegalStateException> { fixture(start, text).stream(request) { error("receiver") } }
    }

    @Test
    fun unfinishedJsonIsFlaggedInsteadOfExecutingPartialArguments() = runTest {
        val broken = """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"n\":"}}"""
        val result = fixture(start, call, broken, end(2), reason("tool_use"), stop).stream(request) {}
        assertEquals(StopReason.TOOL_USE, result.stopReason)
        assertTrue(result.calls.single().arguments.isEmpty())
        assertNotNull(result.calls.single().fields.string("argumentsError"))
    }

    @Test
    fun cancellationClosesStalledReadAndPreservesInitialUsage() = runTest {
        val entered = CompletableDeferred<Unit>()
        var closed = false
        val stalled = AnthropicMessages(ChatHttpTransport { _, receive ->
            receive(200, flow {
                emit(bytes(start, text))
                entered.complete(Unit)
                try { awaitCancellation() } finally { closed = true }
            })
        })
        val pending = async { stalled.stream(request) {} }
        entered.await()
        request.signal.abort()
        val result = pending.await()
        assertEquals(StopReason.ABORTED, result.stopReason)
        assertEquals("part", result.text)
        assertEquals("24", result.fields.getValue("usage").jsonObject.string("totalTokens"))
        assertTrue(closed)
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            stalled.stream(request.copy(signal = AbortSignal())) {}
        }
        cancelled.cancel()
        assertFailsWith<CancellationException> { cancelled.await() }
    }

    @Test
    fun doesNotSendMissingAuthOrInvalidHeadersOrUnsupportedRequiredSchemas() = runTest {
        val blocked = AnthropicMessages(ChatHttpTransport { _, _ -> fail("must not send") })
        val strict = ToolDeclaration("search", "Find", json("""{"type":"object"}"""),
            json("""{"type":"json_schema","strict":"require"}"""))
        val initial = Transcript.initial(null, listOf(strict))!!
        val invalid = request.copy(options = json("""{"apiKey":"bad\r\ninjected: true"}"""))
        val unauthenticated = request.copy(options = json("{}"))
        val mismatch = request.copy(model = Model(JsonObject(model.fields + ("api" to JsonPrimitive("openai-responses")))))
        for (bad in listOf(invalid, unauthenticated, mismatch, request.copy(messages = listOf(initial)))) {
            assertEquals(StopReason.ERROR, blocked.stream(bad) {}.stopReason)
        }
        request.signal.abort()
        assertEquals(StopReason.ABORTED, blocked.stream(request) {}.stopReason)
    }
}
