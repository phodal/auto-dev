package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.provider.ChatHttpRequest
import cc.unitmesh.autodev.ai.provider.ChatHttpTransport
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class ProxyStreamTest {
    private val model = Model("model", "fixture", "openai-responses")
    private val request = ModelRequest(model, listOf(Message.user("question")), AbortSignal())
    private val secret = "opaque-proxy-token"
    private val start = """{"type":"start"}"""
    private val text = """{"type":"text_start","contentIndex":0}"""
    private val delta = """{"type":"text_delta","contentIndex":0,"delta":"result"}"""
    private val finishText = """{"type":"text_end","contentIndex":0,"contentSignature":"msg_1"}"""
    private val done = """{"type":"done","reason":"stop","usage":{"totalTokens":42},"providerThinkingLevel":"high"}"""
    private val call = """{"type":"toolcall_start","contentIndex":0,"id":"c1","toolName":"count"}"""
    private val arguments = """{"type":"toolcall_delta","contentIndex":0,"delta":"{\"n\":1}"}"""
    private val finishCall = """{"type":"toolcall_end","contentIndex":0,"toolCall":{"type":"toolCall","id":"c1","name":"count","namespace":"dynamic","arguments":{"n":7}}}"""
    private val useTools = """{"type":"done","reason":"toolUse","usage":{"totalTokens":10}}"""
    private val declaration = ToolDeclaration(
        "count", "Counter", obj("""{"type":"object","properties":{"n":{"type":"integer"}},"required":["n"]}""")
    )
    private fun obj(value: String) = Json.parseToJsonElement(value).jsonObject
    private fun provider(transport: ChatHttpTransport) = ProxyStream("https://fixture.invalid/root/", secret, transport)
    private fun data(vararg events: String) = events.joinToString("\r\n") { "data: $it" }.encodeToByteArray()
    private fun fixture(vararg events: String) = provider { _, receive -> receive(200, flowOf(data(*events))) }

    @Test
    fun sendsOnlySerializableProxyOptionsAndReplaysToolResultsThroughTheAgentLoop() = runTest {
        val requests = mutableListOf<ChatHttpRequest>()
        val stream = provider { wire, receive ->
            requests.add(wire)
            val body = when (requests.size) {
                1 -> data(start, call, arguments, finishCall, useTools)
                2 -> data(start, text, delta, finishText, done)
                else -> fail("Unexpected extra turn")
            }
            receive(200, flowOf(body))
        }
        val options = buildJsonObject {
            put("apiKey", "provider-private")
            put("authToken", "host-private")
            put("proxyUrl", "other")
            put("signal", true)
            put("onPayload", "host-private")
            put("temperature", 0.25)
            put("maxTokens", 128)
            put("cacheRetention", "short")
            put("disableContinuation", true)
            put("maxRetryDelayMs", 500)
            put("transport", "sse")
            putJsonObject("samplingParams") { put("top_p", 0.9) }
            putJsonObject("thinkingBudgets") { put("high", 2000) }
            putJsonObject("metadata") { put("task", "work") }
            putJsonObject("headers") { put("X-Client", "host") }
        }
        val executor = AgentTool(declaration) { id, args, _, _ ->
            assertEquals("c1", id)
            ToolResult.text("count ${args.string("n")}")
        }
        val events = mutableListOf<AgentEvent>()
        val config = LoopConfig(model, stream, thinkingLevel = "high", sessionId = "session", options = options)
        val messages = runAgentLoop(request.messages, AgentContext(tools = listOf(executor)), config) { events.add(it) }
        assertEquals(2, requests.size)
        assertEquals("result", messages.last().text)
        assertEquals("count 7", messages.single { it.role == "toolResult" }.text)
        val callFrame = events.filterIsInstance<AgentEvent.MessageUpdate>().single { it.frame.type == "toolcall_end" }.frame
        assertEquals("dynamic", callFrame.fields.getValue("toolCall").jsonObject.string("namespace"))
        assertEquals("msg_1", messages.last().fields.objects("content").single().string("textSignature"))
        assertEquals("https://fixture.invalid/root/api/stream", requests.first().url)
        assertTrue(requests.all { it.headers["authorization"] == "Bearer $secret" })
        assertTrue(requests.none { secret in it.body || "private" in it.body })
        val body = obj(requests.last().body)
        assertEquals(model.fields, body["model"])
        val history = body.getValue("context").jsonObject.objects("messages")
        assertEquals(listOf("system", "user", "assistant", "toolResult"), history.map { it.string("role") })
        assertEquals("count 7", Message(history.last()).text)
        val sent = body.getValue("options").jsonObject
        assertEquals(setOf(
            "temperature", "samplingParams", "maxTokens", "reasoning", "cacheRetention", "sessionId",
            "disableContinuation", "headers", "metadata", "transport", "thinkingBudgets", "maxRetryDelayMs"
        ), sent.keys)
        assertEquals("high", sent.string("reasoning"))
        assertEquals("session", sent.string("sessionId"))
        assertEquals(options["metadata"], sent["metadata"])
    }

    @Test
    fun interleavedTextAndThinkingRetainSignaturesAndUtf8AcrossPacketBoundaries() = runTest {
        val name = "\u4e2d\ud83e\uddea"
        val wire = data(
            start, text, """{"type":"thinking_start","contentIndex":1}""",
            """{"type":"thinking_delta","contentIndex":1,"delta":"check"}""",
            delta.replace("result", name), """{"type":"future_event"}""",
            """{"type":"thinking_end","contentIndex":1,"contentSignature":"rs"}""", finishText, done,
        )
        val frames = mutableListOf<AssistantFrame>()
        val answer = provider { _, receive ->
            receive(200, flow { for (byte in wire) emit(byteArrayOf(byte)) })
        }.stream(request) { frames.add(it) }
        assertEquals(StopReason.STOP, answer.stopReason)
        assertEquals(name, answer.text)
        assertEquals("high", answer.fields.string("providerThinkingLevel"))
        assertEquals(42, answer.fields.getValue("usage").jsonObject.getValue("totalTokens").jsonPrimitive.int)
        assertTrue(answer.fields.getValue("durationMs").jsonPrimitive.long >= 0)
        assertEquals("rs", answer.fields.objects("content")[1].string("thinkingSignature"))
        assertEquals(
            listOf("start", "text_start", "thinking_start", "thinking_delta", "text_delta", "thinking_end", "text_end"),
            frames.map { it.type },
        )
        assertEquals("check", frames[5].fields.string("content"))
        assertEquals(name, frames.last().fields.string("content"))
        assertEquals("pending", frames.first().partial.fields.string("stopReason"))
        assertTrue(frames.first().partial.fields.objects("content").isEmpty())
        assertEquals("", frames[1].partial.text)
    }

    @Test
    fun interleavedCallsKeepIndependentPreviewsAndAcceptAuthoritativeReplacements() = runTest {
        val frames = mutableListOf<AssistantFrame>()
        fun second(event: String) = event.replace("\"contentIndex\":0", "\"contentIndex\":1").replace("c1", "c2")
        val response = fixture(
            start, call, second(call), arguments, second(arguments.replace(":1}", ":2}")),
            second(finishCall.replace(":7}", ":9}")), finishCall, useTools,
        ).stream(request) { frames.add(it) }
        assertEquals(StopReason.TOOL_USE, response.stopReason)
        assertEquals(listOf("c1", "c2"), response.calls.map { it.id })
        assertEquals(listOf("7", "9"), response.calls.map { it.arguments.string("n") })
        val partial = frames.filter { it.type == "toolcall_delta" }
        assertEquals(listOf("1", null), partial.first().partial.calls.map { it.arguments.string("n") })
        assertEquals(listOf("1", "2"), partial.last().partial.calls.map { it.arguments.string("n") })
        assertTrue(frames.none { "partialJson" in it.partial.fields.toString() })
        assertEquals(listOf("1", "0"), frames.filter { it.type == "toolcall_end" }.map { it.fields.string("contentIndex") })
    }

    @Test
    fun invalidFramesOrMissingTerminalNeverDispatchAPreview() = runTest {
        var executions = 0
        val tool = AgentTool(declaration) { _, _, _, _ -> executions++; ToolResult.text("wrong") }
        for (stream in listOf(
            fixture(start, call, arguments, useTools),
            fixture(start, call, arguments, finishCall, "[DONE]"),
            fixture(start, call, arguments, finishCall),
            fixture(start, call, arguments, finishCall.replace("c1", "other"), useTools),
            fixture(start, call, arguments, finishCall.replace("count", "other"), useTools),
            fixture(start, call, arguments, finishCall.replace("{\"n\":7}", "[]"), useTools),
            fixture(start, call, arguments, finishCall, finishCall, useTools),
            fixture(start, call, text, useTools),
            fixture(start, text, arguments, done),
            fixture(start, delta, done),
            fixture(start, text.replace(":0", ":2147483647"), done),
            fixture(start, useTools),
            fixture(start, done.replace("stop", "aborted")),
            fixture(start, "invalid $secret"),
        )) {
            val config = LoopConfig(model, stream, finishTurn = { _, _ -> TurnAction.END })
            val messages = runAgentLoop(request.messages, AgentContext(tools = listOf(tool)), config)
            assertEquals(StopReason.ERROR, messages.last().stopReason)
            assertFalse(secret in messages.last().fields.toString())
            assertTrue(messages.none { it.role == "toolResult" })
        }
        assertEquals(0, executions)
        val truncated = fixture(start, call, arguments, done.replace("stop", "length")).stream(request) {}
        assertEquals(StopReason.LENGTH, truncated.stopReason)
        assertEquals("1", truncated.calls.single().arguments.string("n"))
        val config = LoopConfig(
            model, fixture(start, call, arguments, done.replace("stop", "length")),
            finishTurn = { _, _ -> TurnAction.END },
        )
        val result = runAgentLoop(request.messages, AgentContext(tools = listOf(tool)), config)
        assertEquals("toolResult", result.last().role)
        assertTrue(result.last().fields.getValue("isError").jsonPrimitive.boolean)
        assertEquals(0, executions)
    }

    @Test
    fun rejectsPrematureEofAndReturnsImmediatelyAtTerminalWithoutReadingPastIt() = runTest {
        val early = fixture(start, text, delta).stream(request) {}
        assertEquals(StopReason.ERROR, early.stopReason)
        assertEquals("result", early.text)
        assertTrue("Connection closed by proxy server" in early.fields.string("errorMessage").orEmpty())
        val broken = provider { _, receive ->
            receive(200, flow {
                emit(data(start, text, delta) + byteArrayOf(10))
                error("connection reset $secret")
            })
        }.stream(request) {}
        assertEquals(StopReason.ERROR, broken.stopReason)
        assertEquals("result", broken.text)
        assertEquals(early.fields.string("errorMessage"), broken.fields.string("errorMessage"))
        val terminal = provider { _, receive ->
            receive(200, flow {
                emit(data(start, text, delta, finishText, done) + byteArrayOf(10))
                fail("A terminal line must stop a long-lived HTTP response")
            })
        }.stream(request) {}
        assertEquals(StopReason.STOP, terminal.stopReason)
        assertEquals("result", terminal.text)
    }

    @Test
    fun boundsErrorResponsesAndKeepsConcurrentStreamsIndependent() = runTest {
        val hanging = provider { _, receive -> receive(503, flow { awaitCancellation() }) }
        assertEquals("Proxy error: 503", hanging.stream(request) {}.fields.string("errorMessage"))
        val tooLarge = provider { _, receive -> receive(502, flowOf(ByteArray(17 * 1024))) }
        assertEquals("Proxy error: 502", tooLarge.stream(request) {}.fields.string("errorMessage"))
        val firstReady = CompletableDeferred<Unit>()
        val secondReady = CompletableDeferred<Unit>()
        val stream = provider { wire, receive ->
            val first = obj(wire.body).getValue("options").jsonObject.string("sessionId") == "one"
            receive(200, flow {
                emit(data(start, text, delta.replace("result", if (first) "one" else "two")) + byteArrayOf(10))
                if (first) {
                    firstReady.complete(Unit)
                    secondReady.await()
                } else {
                    firstReady.await()
                    secondReady.complete(Unit)
                }
                emit(data(finishText, done))
            })
        }
        val one = async { stream.stream(request.copy(sessionId = "one", signal = AbortSignal())) {} }
        val two = async { stream.stream(request.copy(sessionId = "two", signal = AbortSignal())) {} }
        assertEquals("one", one.await().text)
        assertEquals("two", two.await().text)
    }

    @Test
    fun preservesServerAbortAndErrorMetadataWhileRedactingCredentials() = runTest {
        for (stop in listOf(StopReason.ABORTED, StopReason.ERROR)) {
            val frame = """{"type":"error","reason":"${stop.wire}","errorMessage":"blocked $secret","usage":{"output":2},"providerThinkingLevel":"low"}"""
            val answer = fixture(start, text, delta, frame).stream(request) {}
            assertEquals(stop, answer.stopReason)
            assertEquals("result", answer.text)
            assertEquals("low", answer.fields.string("providerThinkingLevel"))
            assertEquals("2", answer.fields.getValue("usage").jsonObject.string("output"))
            assertEquals("blocked [redacted]", answer.fields.string("errorMessage"))
        }
        val denied = provider { _, receive ->
            receive(403, flowOf("""{"error":"denied $secret"}""".encodeToByteArray()))
        }
        assertEquals("Proxy error: denied [redacted]", denied.stream(request) {}.fields.string("errorMessage"))
        val rejected = provider { _, receive -> receive(502, flowOf(secret.encodeToByteArray())) }
        assertEquals("Proxy error: 502", rejected.stream(request) {}.fields.string("errorMessage"))
        val transport = provider { _, _ -> error("failure $secret") }
        val answer = transport.stream(request) {}
        assertEquals(StopReason.ERROR, answer.stopReason)
        assertFalse(secret in answer.fields.toString())
        assertFailsWith<IllegalStateException> { fixture(start, done).stream(request) { error("Listener failed") } }
    }

    @Test
    fun abortStopsHeadersAndBodyWhileCallerCancellationStillPropagates() = runTest {
        val stopped = provider { _, _ -> fail("Aborted request reached HTTP") }
        val aborted = request.copy(signal = AbortSignal().also { it.abort() })
        assertEquals(StopReason.ABORTED, stopped.stream(aborted) {}.stopReason)
        for (duringBody in listOf(false, true)) {
            val ready = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Unit>()
            val signal = AbortSignal()
            val stream = provider { _, receive ->
                try {
                    if (duringBody) receive(200, flow {
                        emit(data(start, text, delta) + byteArrayOf(10))
                        ready.complete(Unit)
                        awaitCancellation()
                    }) else {
                        ready.complete(Unit)
                        awaitCancellation()
                    }
                } finally {
                    closed.complete(Unit)
                }
            }
            val run = async { stream.stream(request.copy(signal = signal)) {} }
            ready.await()
            signal.abort()
            val result = run.await()
            assertEquals(StopReason.ABORTED, result.stopReason)
            assertEquals(if (duringBody) "result" else "", result.text)
            assertTrue(closed.isCompleted)
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { stream.stream(request) {} }
            cancelled.cancel()
            assertFailsWith<CancellationException> { cancelled.await() }
        }
    }
}
