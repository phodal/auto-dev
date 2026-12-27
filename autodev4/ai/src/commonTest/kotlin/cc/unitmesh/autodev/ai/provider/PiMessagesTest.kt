package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class PiMessagesTest {
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
    private val model = Model(json("""{"api":"pi-messages","id":"route","provider":"fixture","baseUrl":"https://gateway.invalid/v1//"}"""))
    private val request = ModelRequest(model, listOf(Message.user("go")), AbortSignal(), options = json("""{
        "apiKey":"fixture-key","debug":true,"headers":{"X-Host":"fixture-header"},"maxTokens":128,
        "toolChoice":"auto","env":{"PI_CACHE_RETENTION":"long"},"private":"host"
    }"""))
    private val start = """{"type":"start"}"""
    private val call = """{"type":"toolcall_start","contentIndex":0,"id":"a","toolName":"read"}"""
    private val delta = """{"type":"toolcall_delta","contentIndex":0,"delta":"{\"path\":\"a"}"""
    private val end = """{"type":"toolcall_end","contentIndex":0,"toolCall":{"type":"toolCall","id":"a","name":"read","arguments":{"path":"final"}}}"""
    private val done = """{"type":"done","reason":"toolUse","usage":${emptyUsage()},"responseId":"r","responseModel":"served","providerThinkingLevel":"low"}"""

    private fun bytes(vararg events: String) = events.joinToString("") { "data: $it\r\n\r\n" }.encodeToByteArray()
    private fun fixture(vararg events: String) = PiMessages(ChatHttpTransport { _, receive ->
        receive(200, flowOf(bytes(*events)))
    })

    @Test
    fun postsOnlyTranscriptAndWireOptionsAndStopsAtTerminal() = runTest {
        lateinit var http: ChatHttpRequest
        val provider = PiMessages(ChatHttpTransport { wire, receive ->
            http = wire
            receive(200, flow {
                for (byte in bytes(start, "null", call, delta, end, done)) emit(byteArrayOf(byte))
                fail("Read past terminal event")
            })
        })
        val history = listOf(Transcript.initial("rules", emptyList())!!) + request.messages
        val frames = mutableListOf<AssistantFrame>()
        val observed = mutableListOf<String>()
        val result = provider.stream(request.copy(messages = history, sessionId = "s", thinkingLevel = "low"), { frame ->
            assertEquals(observed.last(), frame.type)
            frames.add(frame)
        }) { event ->
            yield()
            observed.add(event.getValue("type").jsonPrimitive.content)
        }
        assertEquals("https://gateway.invalid/v1/messages?debug=1", http.url)
        assertEquals("Bearer fixture-key", http.headers["authorization"])
        assertEquals("fixture-header", http.headers["x-host"])
        val payload = json(http.body)
        assertEquals(setOf("context", "model", "options"), payload.keys)
        assertEquals("route", payload.string("model"))
        assertEquals(history.map { it.fields }, payload.getValue("context").jsonObject.objects("messages"))
        assertEquals(json("""{"reasoning":"low","cacheRetention":"long","maxTokens":128,"sessionId":"s","toolChoice":"auto"}"""), payload["options"])
        assertEquals(listOf("start", "toolcall_start", "toolcall_delta", "toolcall_end", "done"), observed)
        assertEquals(observed.dropLast(1), frames.map { it.type })
        assertTrue(frames.all { it.partial.fields.string("stopReason") == "pending" })
        val preview = frames[2].partial.calls.single()
        assertEquals("a", preview.arguments.string("path"))
        assertEquals(setOf("id", "type", "name", "arguments"), preview.fields.keys)
        assertEquals(StopReason.TOOL_USE, result.stopReason)
        assertEquals("final", result.calls.single().arguments.string("path"))
        assertEquals("r", result.fields.string("responseId"))
        assertEquals("served", result.fields.string("responseModel"))
        assertEquals("low", result.fields.string("providerThinkingLevel"))
    }

    @Test
    fun preservesSignedBlocksUsageAndRewriteOnServerError() = runTest {
        val usage = JsonObject(emptyUsage() + ("input" to JsonPrimitive(17)))
        val rewrite = json("""{"policyId":"redact","changed":true}""")
        val result = fixture(
            start, """{"type":"thinking_start","contentIndex":0}""",
            """{"type":"thinking_delta","contentIndex":0,"delta":"plan"}""",
            """{"type":"thinking_end","contentIndex":0,"content":"","contentSignature":"proof","redacted":true}""",
            """{"type":"text_start","contentIndex":1}""",
            """{"type":"text_delta","contentIndex":1,"delta":"part"}""",
            """{"type":"text_end","contentIndex":1,"content":"answer","contentSignature":"sig"}""",
            """{"type":"error","reason":"error","errorMessage":"Upstream unavailable","usage":$usage,"rewrite":$rewrite}""",
        ).stream(request) {}
        assertEquals(StopReason.ERROR, result.stopReason)
        assertEquals("Upstream unavailable", result.fields.string("errorMessage"))
        assertEquals(usage, result.fields["usage"])
        assertEquals("answer", result.text)
        val content = result.fields.objects("content")
        assertEquals("proof", content[0].string("thinkingSignature"))
        assertTrue(content[0].enabled("redacted"))
        assertEquals("sig", content[1].string("textSignature"))
        val diagnostic = result.fields.objects("diagnostics").single()
        assertEquals("pi_messages_rewrite", diagnostic.string("type"))
        assertEquals(rewrite, diagnostic["details"])
    }

    @Test
    fun rejectsBadIndexesAndIncompleteCalls() = runTest {
        for (index in listOf("-1", "4294967000", "0.5", "\"0\"", "\"__proto__\"")) {
            val invalid = fixture("""{"type":"text_start","contentIndex":$index}""").stream(request) {}
            assertContains(invalid.fields.string("errorMessage").orEmpty(), "Invalid contentIndex")
        }
        for (provider in listOf(
            fixture(delta), fixture(call, delta, "[DONE]"), fixture(call, end), fixture(call, delta, done),
            fixture(call, end.replace("\"a\"", "\"b\""), done), fixture(call, end, "{"), fixture(done),
        )) {
            val result = provider.stream(request) {}
            assertEquals(StopReason.ERROR, result.stopReason)
            assertTrue(result.calls.isEmpty())
        }
        assertFailsWith<IllegalStateException> { fixture(start).stream(request) { error("receiver") } }
    }

    @Test
    fun rejectsMissingAuthAndRedirectsAndScreensGatewayErrors() = runTest {
        val blocked = PiMessages(ChatHttpTransport { _, _ -> fail("Unexpected request") })
        for (options in listOf(json("{}"), json("""{"apiKey":"bad\r\nheader"}"""))) {
            assertEquals(StopReason.ERROR, blocked.stream(request.copy(options = options)) {}.stopReason)
        }
        val redirect = PiMessages(ChatHttpTransport { _, receive -> receive(307, flow { fail("Read redirect") }) })
        assertEquals(StopReason.ERROR, redirect.stream(request) {}.stopReason)
        val body = """{"error":{"message":"Token expired","code":"unauthorized","details":"fixture-key"}}"""
        val denied = PiMessages(ChatHttpTransport { _, receive -> receive(401, flowOf(body.encodeToByteArray())) })
        val response = denied.stream(request) {}
        assertContains(response.fields.string("errorMessage").orEmpty(), "Token expired (unauthorized)")
        val diagnostic = response.fields.objects("diagnostics").single()
        assertEquals("pi_messages_response_failure", diagnostic.string("type"))
        assertEquals("401", diagnostic.getValue("details").jsonObject.string("status"))
        val leaked = """{"type":"error","reason":"error","usage":{},"errorMessage":"Bad fixture-header"}"""
        for (result in listOf(response, fixture(leaked).stream(request) {},
            PiMessages(ChatHttpTransport { _, _ -> error("fixture-key") }).stream(request) {})) {
            assertEquals(StopReason.ERROR, result.stopReason)
            assertFalse("fixture-key" in result.fields.toString() || "fixture-header" in result.fields.toString())
        }
    }

    @Test
    fun abortClosesStalledBodyAndParentCancellationPropagates() = runTest {
        val entered = CompletableDeferred<Unit>()
        var closed = false
        val provider = PiMessages(ChatHttpTransport { _, receive ->
            receive(200, flow {
                emit(bytes(start, call))
                entered.complete(Unit)
                try { awaitCancellation() } finally { closed = true }
            })
        })
        val pending = async { provider.stream(request) {} }
        entered.await()
        request.signal.abort()
        assertEquals(StopReason.ABORTED, pending.await().stopReason)
        assertTrue(closed)
        val child = async(start = CoroutineStart.UNDISPATCHED) {
            provider.stream(request.copy(signal = AbortSignal())) {}
        }
        child.cancel()
        assertFailsWith<CancellationException> { child.await() }
    }
}
