package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.test.*

class CodexResponsesTest {
    private val model = Model(buildJsonObject {
        put("api", "openai-codex-responses")
        put("id", "test")
        put("provider", "openai-codex")
        put("baseUrl", "https://fixture.invalid/backend-api/")
        put("reasoning", true)
        put("maxTokens", 250)
        putJsonObject("headers") { put("X-Remove", "default") }
        putJsonObject("cost") { put("input", 2.0); put("output", 4.0) }
        putJsonObject("thinkingLevelMap") {
            put("off", "none")
            put("minimal", JsonNull)
            put("xhigh", "xhigh")
            put("max", "max")
        }
        putJsonObject("compat") { put("supportsMidConvoEffort", true) }
    })
    private val options = buildJsonObject {
        put("apiKey", "opaque-fixture")
        put("accountId", "test-account")
        put("transport", "sse")
    }
    private val request = ModelRequest(model, listOf(Message.user("prompt")), AbortSignal(), options = options)
    private val done = """{"type":"response.done","response":{"id":"resp_test","status":"completed","end_turn":false}}"""
    private val call = """{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"read","arguments":"{}"}}"""
    private fun bytes(event: String) = "data: $event\n\n".encodeToByteArray()
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun buildsStatelessSseUsingOnlyExplicitHostCredentials() = runTest {
        val claim = """{"https://api.openai.com/auth":{"chatgpt_account_id":"test-account"}}"""
        val token = "fixture." + Base64.encode(claim.encodeToByteArray()).trimEnd('=') + ".fixture"
        val tool = ToolDeclaration("read", "Read", obj("""{"type":"object"}"""))
        val history = listOf(Transcript.initial("Rules", listOf(tool))!!, Message.user("Hi"))
        val settings = buildJsonObject {
            put("apiKey", token)
            put("toolChoice", "required")
            put("textVerbosity", "high")
            put("maxTokens", 4)
            putJsonObject("headers") {
                put("x-remove", JsonNull)
                put("Authorization", "ignored")
                put("ChatGPT-Account-Id", "ignored")
                put("Originator", "fixture-host")
            }
        }
        val session = "s".repeat(63) + "\ud83e\uddea" + "more"
        lateinit var wire: ChatHttpRequest
        val provider = CodexResponses(ChatHttpTransport { http, receive ->
            wire = http
            receive(200, flowOf(bytes(done)))
        })
        val answer = provider.stream(request.copy(
            messages = history, sessionId = session, options = settings, thinkingLevel = "max",
        )) {}
        assertEquals(StopReason.STOP, answer.stopReason)
        assertEquals("max", answer.fields.string("providerThinkingLevel"))
        assertEquals("https://fixture.invalid/backend-api/codex/responses", wire.url)
        assertEquals("Bearer $token", wire.headers["authorization"])
        assertEquals("test-account", wire.headers["chatgpt-account-id"])
        assertEquals("responses=experimental", wire.headers["openai-beta"])
        assertEquals("fixture-host", wire.headers["originator"])
        assertFalse("x-remove" in wire.headers)
        assertFalse(token in wire.body + answer + wire)
        assertFalse("test-account" in wire.body + answer + wire)
        val body = obj(wire.body)
        val key = session.dropLast(4)
        assertEquals(key, body.string("prompt_cache_key"))
        assertEquals(key, wire.headers["session-id"])
        assertEquals(key, wire.headers["x-client-request-id"])
        assertFalse("instructions" in body || "previous_response_id" in body)
        assertEquals("developer", body.objects("input").first().string("role"))
        assertEquals("max", body.getValue("reasoning").jsonObject.string("effort"))
        assertEquals("auto", body.getValue("reasoning").jsonObject.string("summary"))
        assertEquals("high", body.getValue("text").jsonObject.string("verbosity"))
        assertEquals("required", body.string("tool_choice"))
        assertEquals(JsonPrimitive(true), body["parallel_tool_calls"])
        assertEquals(JsonPrimitive(false), body["store"])
        assertEquals(JsonNull, body.objects("tools").single()["strict"])
        assertEquals(16, body.getValue("max_output_tokens").jsonPrimitive.int)
    }

    @Test
    fun preservesFirstRetainedEffortAndEmitsOnlyActualChanges() {
        fun assistant(level: String): Message {
            val reply = Message.assistant(model, listOf(textBlock("reply")))
            return Message(JsonObject(reply.fields + ("providerThinkingLevel" to JsonPrimitive(level))))
        }
        val first = assistant("high")
        val dropped = Message(JsonObject(first.fields + mapOf(
            "stopReason" to JsonPrimitive("error"), "providerThinkingLevel" to JsonPrimitive("low")
        )))
        val history = listOf(dropped, Message.user("one"), first, Message.user("two"), assistant("high"),
            Message.user("three"), assistant("low"), Message.user("four"))
        val wire = CodexRequest(request.copy(messages = history, thinkingLevel = "off"), simple = true).http()
        val body = obj(wire.body)
        assertEquals("high", body.getValue("reasoning").jsonObject.string("effort"))
        val changes = body.objects("input").filter { it.string("type") == "configuration_update" }
        assertEquals(listOf("low", "none"), changes.map { it.getValue("reasoning").jsonObject.string("effort") })
        assertEquals(changes.last(), body.objects("input").last())
    }

    @Test
    fun respectsMinimalLevelMappingAndCacheOptOutWithoutDuplicatingEndpointSuffixes() {
        for (suffix in listOf("", "/codex", "/codex/responses/")) {
            val target = Model(JsonObject(model.fields + ("baseUrl" to JsonPrimitive("https://fixture.invalid$suffix"))))
            val settings = JsonObject(options + ("cacheRetention" to JsonPrimitive("none")))
            val outgoing = request.copy(model = target, sessionId = "private-session", thinkingLevel = "minimal", options = settings)
            val wire = CodexRequest(outgoing, simple = true).http()
            assertEquals("https://fixture.invalid/codex/responses", wire.url)
            assertFalse("private-session" in wire.headers.toString() + wire.body)
            assertEquals("low", obj(wire.body).getValue("reasoning").jsonObject.string("effort"))
        }
    }

    @Test
    fun finishesOnDoneWithoutWaitingForEofAndPricesTheSelectedTier() = runTest {
        val events = listOf(
            """{"type":"response.output_item.added","item":{"type":"message","id":"msg"}}""",
            """{"type":"response.output_text.delta","delta":"hi"}""",
            """{"type":"response.output_item.done","item":{"type":"message","id":"msg","content":[{"type":"output_text","text":"hi"}]}}""",
            """{"type":"response.done","response":{"status":"completed","end_turn":false,"service_tier":"default","usage":{"input_tokens":3,"output_tokens":2}}}"""
        )
        val transport = ChatHttpTransport { _, receive ->
            receive(200, flow {
                events.forEach { emit(bytes(it)) }
                fail("Read past response.done")
            })
        }
        val settings = JsonObject(options + ("serviceTier" to JsonPrimitive("priority")))
        val observed = mutableListOf<JsonObject>()
        val result = CodexResponses(transport).stream(request.copy(options = settings), {}, simple = false) {
            observed.add(it)
        }
        assertEquals(events.map(::obj), observed)
        assertEquals(StopReason.STOP, result.stopReason)
        assertEquals("hi", result.text)
        assertEquals(JsonPrimitive(false), result.fields["endTurn"])
        val cost = result.fields.getValue("usage").jsonObject.getValue("cost").jsonObject
        assertEquals(0.000028, cost.getValue("total").jsonPrimitive.double, 1e-12)
    }

    @Test
    fun failsClosedForMissingCredentialsUnsupportedTransportsOrIncompleteCalls() = runTest {
        val blocked = CodexResponses(ChatHttpTransport { _, _ -> fail("Unexpected host transport call") })
        for (settings in listOf(
            JsonObject(emptyMap()),
            obj("""{"apiKey":"bad-fixture"}"""),
            JsonObject(options + ("transport" to JsonPrimitive("websocket-cached"))),
            JsonObject(options + ("accountId" to JsonPrimitive("unsafe\r\naccount"))),
        )) {
            val failure = blocked.stream(request.copy(options = settings)) {}
            assertEquals(StopReason.ERROR, failure.stopReason)
            assertFalse("fixture" in failure.fields.toString())
        }
        for (events in listOf(listOf(call), listOf(call, done), listOf(
            call, """{"type":"response.failed","response":{"error":{"message":"private"}}}"""
        ))) {
            val transport = ChatHttpTransport { _, receive -> receive(200, events.asFlow().map(::bytes)) }
            val failure = CodexResponses(transport).stream(request) {}
            assertEquals(StopReason.ERROR, failure.stopReason)
            assertFalse("private" in failure.fields.toString())
        }
    }

    @Test
    fun limitsOnlyHeaderWaitAndCancelsStalledBodies() = runTest {
        val timed = request.copy(options = JsonObject(options + ("timeoutMs" to JsonPrimitive(10))))
        val stalled = CodexResponses(ChatHttpTransport { _, _ -> awaitCancellation() })
        assertEquals(StopReason.ERROR, stalled.stream(timed) {}.stopReason)
        val slow = CodexResponses(ChatHttpTransport { _, receive ->
            receive(200, flow { delay(50); emit(bytes(done)) })
        })
        assertEquals(StopReason.STOP, slow.stream(timed) {}.stopReason)
        val signal = AbortSignal()
        val ready = CompletableDeferred<Unit>()
        val body = CodexResponses(ChatHttpTransport { _, receive ->
            receive(200, flow { ready.complete(Unit); awaitCancellation() })
        })
        val running = async { body.stream(timed.copy(signal = signal)) {} }
        ready.await()
        signal.abort()
        assertEquals(StopReason.ABORTED, running.await().stopReason)
    }
}
