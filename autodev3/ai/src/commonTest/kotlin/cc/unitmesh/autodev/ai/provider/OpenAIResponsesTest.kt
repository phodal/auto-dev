package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class OpenAIResponsesTest {
    private fun obj(json: String) = Json.parseToJsonElement(json).jsonObject

    private val model = Model(buildJsonObject {
        put("id", "model")
        put("provider", "openai")
        put("api", "openai-responses")
        put("baseUrl", "https://fixture.invalid/v1/")
        put("reasoning", true)
        putJsonArray("input") { add("text"); add("image") }
        putJsonObject("compat") {
            put("supportsMidConvoEffort", true)
            put("supportsOpenAIGrammarTools", true)
            put("supportsStrictMode", true)
        }
        putJsonObject("headers") { put("X-Client", "default") }
        putJsonObject("cost") {
            put("input", 2)
            put("output", 4)
            put("cacheRead", 1)
            put("cacheWrite", 3)
        }
    })
    private val request = ModelRequest(model, listOf(Message.user("hello")), AbortSignal())
    private val terminal = """{"type":"response.completed","response":{"id":"resp","status":"completed"}}"""
    private val pending = """{"type":"response.output_item.added","output_index":2,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"read","arguments":""}}"""
    private val done = """{"type":"response.output_item.done","output_index":2,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"read","arguments":"{\"q\":\"yes\"}"}}"""
    private val message = """{"type":"response.output_item.added","output_index":1,"item":{"type":"message","id":"msg_1","phase":"final_answer"}}"""
    private val delta = """{"type":"response.output_text.delta","output_index":1,"item_id":"msg_1","delta":"partial"}"""
    private val image = obj("""{"type":"image","data":"YWJj","mimeType":"image/png"}""")

    private fun bytes(event: String) = "data: $event\r\n\r\n".encodeToByteArray()
    private fun fixture(vararg events: String) = OpenAIResponses(ChatHttpTransport { _, receive ->
        receive(200, events.asFlow().map(::bytes))
    })

    @Test
    fun projectsStatelessHistoryImagesAndToolsWithoutHostSecrets() = runTest {
        val schema = obj("""{"type":"object","properties":{"q":{"type":"string"}}}""")
        val strict = obj("""{"type":"json_schema","strict":"require"}""")
        val tool = ToolDeclaration("read", "Lookup", schema, strict)
        val system = Transcript.initial("Rules", listOf(tool))!!
        val call = fixture(done, terminal).stream(request) {}
        val toolResult = Message(buildJsonObject {
            put("role", "toolResult")
            put("toolCallId", call.calls.single().id)
            put("toolName", "read")
            put("details", "internal-only")
            putJsonArray("content") { add(textBlock("result")); add(image) }
        })
        val messages = listOf(system, Message.user("start", listOf(image)), call, toolResult)
        val options = buildJsonObject {
            put("apiKey", "fixture-only")
            putJsonObject("headers") { put("X-Client", "override") }
            put("maxTokens", 3)
            put("temperature", 0.5)
            put("toolChoice", "required")
            put("cacheRetention", "long")
        }
        lateinit var wire: ChatHttpRequest
        val provider = OpenAIResponses(ChatHttpTransport { http, receive ->
            wire = http
            receive(200, flowOf(bytes(terminal)))
        })
        val run = ModelRequest(model, messages, AbortSignal(), "high", "session", options)
        val reply = provider.stream(run) {}
        assertEquals(StopReason.STOP, reply.stopReason)
        assertEquals("high", reply.fields.string("providerThinkingLevel"))
        assertEquals("https://fixture.invalid/v1/responses", wire.url)
        assertEquals("session", wire.headers["session-id"])
        assertEquals("override", wire.headers["x-client"])
        assertEquals("Bearer fixture-only", wire.headers["authorization"])
        assertFalse("fixture-only" in wire.body + wire + run + reply || "internal-only" in wire.body)
        val body = obj(wire.body)
        assertEquals(JsonPrimitive(true), body["stream"])
        assertEquals(JsonPrimitive(false), body["store"])
        assertEquals(JsonPrimitive(16), body["max_output_tokens"])
        assertEquals(JsonPrimitive(0.5), body["temperature"])
        assertEquals("required", body.string("tool_choice"))
        assertEquals("medium", body.getValue("reasoning").jsonObject.string("effort"))
        assertEquals("24h", body.string("prompt_cache_retention"))
        val declared = body.objects("tools").single()
        assertEquals("function", declared.string("type"))
        assertEquals(JsonPrimitive(true), declared["strict"])
        assertEquals(JsonPrimitive(false), declared.getValue("parameters").jsonObject["additionalProperties"])
        assertFalse("additionalProperties" in schema)
        val input = body.objects("input")
        assertEquals("developer", input[0].string("role"))
        assertEquals("Rules", input[0].string("content"))
        assertEquals("input_image", input[1].objects("content").last().string("type"))
        assertEquals("fc_1", input[2].string("id"))
        assertEquals("function_call", input[2].string("type"))
        assertEquals("call_1", input[3].string("call_id"))
        assertEquals("function_call_output", input[3].string("type"))
        assertEquals("data:image/png;base64,YWJj", input[3].objects("output").last().string("image_url"))
        assertEquals("configuration_update", input[4].string("type"))
        assertEquals("high", input[4].getValue("reasoning").jsonObject.string("effort"))
    }

    @Test
    fun decodesSplitUtf8AndBackfillsReasoningWithTerminalUsage() = runTest {
        val unicode = "\u4e2d\ud83e\uddea"
        val events = listOf(
            """{"type":"response.created","response":{"id":"resp"}}""",
            """{"type":"response.output_item.added","output_index":0,"item":{"type":"reasoning","id":"rs"}}""",
            """{"type":"response.reasoning_summary_text.delta","output_index":0,"delta":"Checks"}""",
            """{"type":"response.output_item.done","output_index":0,"item":{"type":"reasoning","id":"rs","summary":[]}}""",
            message,
            """{"type":"response.output_text.delta","output_index":1,"delta":"$unicode"}""",
            """{"type":"response.output_item.done","output_index":1,"item":{"type":"message","id":"msg_1","content":[{"type":"output_text","text":"$unicode"}]}}""",
            """{"type":"response.completed","response":{"status":"completed","service_tier":"flex","output":[{"type":"reasoning","id":"rs","encrypted_content":"opaque"}],"usage":{"input_tokens":15,"input_tokens_details":{"cached_tokens":2,"cache_write_tokens":3},"output_tokens":5,"output_tokens_details":{"reasoning_tokens":4},"total_tokens":20}}}"""
        )
        val received = mutableListOf<String>()
        val frames = mutableListOf<AssistantFrame>()
        val provider = OpenAIResponses(ChatHttpTransport { _, receive ->
            receive(200, flow {
                for (event in events) for (byte in bytes(event)) emit(byteArrayOf(byte))
                fail("Transport consumed bytes past the terminal event")
            })
        })
        val result = provider.stream(request, { frames.add(it) }, simple = true) {
            received.add(requireNotNull(it.string("type")))
        }
        assertEquals(events.map { obj(it).string("type") }, received)
        assertEquals(
            listOf("start", "thinking_start", "thinking_delta", "thinking_end", "text_start", "text_delta", "text_end"),
            frames.map { it.type },
        )
        assertEquals("pending", frames.first().partial.fields.string("stopReason"))
        assertEquals(StopReason.STOP, frames.last().partial.stopReason)
        assertEquals(unicode, result.text)
        assertEquals("resp", result.fields.string("responseId"))
        val thought = result.fields.objects("content").first()
        assertEquals("Checks", thought.string("thinking"))
        val signature = obj(requireNotNull(thought.string("thinkingSignature")))
        assertEquals("opaque", signature.string("encrypted_content"))
        val replay = obj(ResponsesRequest(request.copy(messages = listOf(result))).http().body).objects("input")
        assertEquals(signature, replay.first())
        assertEquals("final_answer", replay.last().string("phase"))
        val usage = result.fields.getValue("usage").jsonObject
        assertEquals(10, usage.getValue("input").jsonPrimitive.int)
        assertEquals(4, usage.getValue("reasoning").jsonPrimitive.int)
        assertEquals(20, usage.getValue("totalTokens").jsonPrimitive.int)
        assertEquals(0.0000255, usage.getValue("cost").jsonObject.getValue("total").jsonPrimitive.double, 1e-12)
    }

    @Test
    fun assemblesInterleavedCallsAndValidatesOnlyFinalJson() = runTest {
        val frames = mutableListOf<AssistantFrame>()
        val result = fixture(
            pending,
            """{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_2","call_id":"call_2","name":"other","arguments":"{"}}""",
            """{"type":"response.function_call_arguments.delta","output_index":2,"delta":"{\"q\":\"y"}""",
            """{"type":"response.function_call_arguments.delta","output_index":0,"delta":"\"n\":1}"}""",
            """{"type":"response.function_call_arguments.done","output_index":2,"arguments":"{\"q\":\"yes\"}"}""",
            """{"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","id":"fc_2","call_id":"call_2","name":"other","arguments":"{\"n\":.5}"}}""",
            done, terminal
        ).stream(request) { frames.add(it) }
        assertEquals(StopReason.TOOL_USE, result.stopReason)
        assertEquals(listOf("call_1|fc_1", "call_2|fc_2"), result.calls.map { it.id })
        assertEquals("yes", result.calls.first().arguments.string("q"))
        assertEquals(JsonObject(emptyMap()), result.calls.last().arguments)
        assertNotNull(result.calls.last().fields.string("argumentsError"))
        assertFalse(frames.any { "partialJson" in it.partial.fields.toString() })
        val deltas = frames.filter { it.type == "toolcall_delta" && it.fields.string("contentIndex") == "0" }
        assertEquals("""{"q":"yes"}""", deltas.joinToString("") { it.fields.string("delta").orEmpty() })
        assertEquals(listOf("1", "0"), frames.filter { it.type == "toolcall_end" }.map { it.fields.string("contentIndex") })
    }

    @Test
    fun rejectsUnfinishedMismatchedAndDuplicateCallIdsEvenAfterAProvisionalStop() = runTest {
        val changed = done.replace("call_1", "other")
        val conflict = pending.replace("fc_1", "fc_2").replace("call_1", "call_2")
        for (provider in listOf(
            fixture(message, delta, "[DONE]"),
            fixture(pending, done),
            fixture(pending, terminal),
            fixture(pending, changed, terminal),
            fixture(pending, conflict, done, terminal),
            fixture(done, done, terminal),
            fixture(pending, """{"type":"response.function_call_arguments.delta","output_index":2,"item_id":"fc_2","delta":"{}"}""", done, terminal),
            fixture(pending, done.replace("\"arguments\":\"{\\\"q\\\":\\\"yes\\\"}\"", "\"arguments\":{}"), terminal),
        )) {
            assertEquals(StopReason.ERROR, provider.stream(request) {}.stopReason)
        }
    }

    @Test
    fun distinguishesTruncationAndFilteringFromACompleteCall() = runTest {
        fun incomplete(reason: String) = """{"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"$reason"}}}"""
        val truncated = fixture(pending, incomplete("max_output_tokens")).stream(request) {}
        assertEquals(StopReason.LENGTH, truncated.stopReason)
        assertEquals("incomplete.max_output_tokens", truncated.fields.string("rawStopReason"))
        val filtered = fixture(done, incomplete("content_filter")).stream(request) {}
        assertEquals(StopReason.ERROR, filtered.stopReason)
        assertEquals("incomplete.content_filter", filtered.fields.string("rawStopReason"))
    }

    @Test
    fun sanitizesErrorsAndRefusesHostFieldOverrides() = runTest {
        val problem = """{"code":"server_error","message":"fixture-secret"}"""
        val forbidden = OpenAIResponses(ChatHttpTransport { _, receive ->
            receive(401, flow { fail("Do not read unauthorized bodies") })
        })
        val limited = OpenAIResponses(ChatHttpTransport { _, receive ->
            receive(429, flowOf("""{"error":$problem}""".encodeToByteArray()))
        })
        for (provider in listOf(
            forbidden, limited,
            OpenAIResponses(ChatHttpTransport { _, _ -> error("fixture-secret") }),
            fixture("""{"type":"response.failed","response":{"status":"failed","error":$problem}}"""),
            fixture("""{"type":"error","message":"fixture-secret"}"""),
            fixture("malformed fixture-secret"),
        )) {
            val result = provider.stream(request) {}
            assertEquals(StopReason.ERROR, result.stopReason)
            assertFalse("fixture-secret" in result.fields.toString())
        }
        val unsafe = OpenAIResponses(ChatHttpTransport { _, _ -> fail("Invalid request reached transport") })
        for (field in listOf("input", "model", "tools", "stream", "store", "instructions", "apiKey", "headers")) {
            val options = buildJsonObject { putJsonObject("samplingParams") { put(field, "invalid") } }
            assertEquals(StopReason.ERROR, unsafe.stream(request.copy(options = options)) {}.stopReason)
        }
        assertFailsWith<IllegalStateException> { fixture(terminal).stream(request) { error("Consumer failed") } }
    }

    @Test
    fun cancelsBeforeSendingAndDuringAStalledStream() = runTest {
        val signal = AbortSignal()
        val reading = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val provider = OpenAIResponses(ChatHttpTransport { _, receive ->
            receive(200, flow {
                emit(bytes(message))
                emit(bytes(delta))
                reading.complete(Unit)
                try { awaitCancellation() } finally { closed.complete(Unit) }
            })
        })
        val running = async { provider.stream(request.copy(signal = signal)) {} }
        reading.await()
        signal.abort()
        val result = running.await()
        assertEquals(StopReason.ABORTED, result.stopReason)
        assertEquals("partial", result.text)
        assertTrue(closed.isCompleted)
        val stopped = OpenAIResponses(ChatHttpTransport { _, _ -> fail("Already cancelled") })
        assertEquals(StopReason.ABORTED, stopped.stream(request.copy(signal = signal)) {}.stopReason)
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { provider.stream(request) {} }
        cancelled.cancel()
        assertFailsWith<CancellationException> { cancelled.await() }
    }

    @Test
    fun replaysGrammarCallsAcrossToolRemovalWithoutRestoringCapabilities() = runTest {
        val schema = obj("""{"type":"object","required":["payload"],"properties":{"payload":{"type":"string"}}}""")
        val grammar = obj("""{"type":"grammar","variants":{"openai_regex":"[a-z]+"}}""")
        val system = Transcript.initial("Rules", listOf(ToolDeclaration("query", "Lookup", schema, grammar)))!!
        val history = listOf(system, Message.user("find"))
        val compat = JsonObject(model.fields.getValue("compat").jsonObject + mapOf(
            "supportsMidConvoSystemMessages" to JsonPrimitive(true),
            "supportsAdditionalTools" to JsonPrimitive(true),
        ))
        val target = Model(JsonObject(model.fields + ("compat" to compat)))
        val turn = request.copy(model = target, messages = history)
        val frames = mutableListOf<AssistantFrame>()
        val start = """{"type":"response.output_item.added","output_index":4,"item":{"type":"custom_tool_call","id":"ctc_a","call_id":"call_a","name":"query","input":"a"}}"""
        val end = """{"type":"response.output_item.done","output_index":4,"item":{"type":"custom_tool_call","id":"ctc_a","call_id":"call_a","name":"query","input":"abc"}}"""
        val result = fixture(
            start,
            """{"type":"response.custom_tool_call_input.delta","output_index":4,"item_id":"ctc_a","delta":"b"}""",
            end, terminal
        ).stream(turn) { frames.add(it) }
        assertEquals(StopReason.TOOL_USE, result.stopReason)
        val json = frames.filter { it.type == "toolcall_delta" }.joinToString("") { it.fields.string("delta").orEmpty() }
        assertEquals(obj("""{"payload":"abc"}"""), obj(json))
        assertEquals(obj(json), result.calls.single().arguments)
        val output = Message(obj("""{"role":"toolResult","toolName":"query","toolCallId":"call_a|ctc_a","content":[]}"""))
        val remove = Message(obj("""{"role":"system","content":"","toolsRemoved":[{"name":"query"}]}"""))
        val replay = obj(ResponsesRequest(turn.copy(messages = history + result + output + remove)).http().body)
        assertFalse("tools" in replay)
        val input = replay.objects("input")
        assertEquals("custom", input.first().objects("tools").single().string("type"))
        assertEquals("abc", input.single { it.string("type") == "custom_tool_call" }.string("input"))
        assertEquals("(no tool output)", input.single { it.string("type") == "custom_tool_call_output" }.string("output"))
        assertTrue("no longer available" in input.last().string("content").orEmpty())
        val changed = fixture(start, end.replace("abc", "xyz"), terminal).stream(turn) {}
        assertEquals(StopReason.ERROR, changed.stopReason)
    }

    @Test
    fun rejectsConflictingResponseIdsAndIncompleteCompletedItems() = runTest {
        val mismatched = fixture("""{"type":"response.created","response":{"id":"other"}}""", done, terminal)
        assertEquals(StopReason.ERROR, mismatched.stream(request) {}.stopReason)
        val incomplete = done.replace("\"name\":\"read\"", "\"name\":\"read\",\"status\":\"incomplete\"")
        assertEquals(StopReason.ERROR, fixture(incomplete, terminal).stream(request) {}.stopReason)
        val limit = """{"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"}}}"""
        assertEquals(StopReason.LENGTH, fixture(incomplete, limit).stream(request) {}.stopReason)
        val orphan = """{"type":"response.completed","response":{"status":"completed","output":[{"type":"function_call","call_id":"other"}]}}"""
        assertEquals(StopReason.ERROR, fixture(done, orphan).stream(request) {}.stopReason)
    }

    @Test
    fun recordsOnlyUsefulReasoningRemovalMetadata() = runTest {
        val report = """{"type":"response.completed","response":{"status":"completed","input_transformations":[null,{"type":"reasoning","action":"removed","id":"rs","reason":"prefix_mismatch","extra":"private"},{"type":"reasoning","action":"removed","id":"other","reason":"turn_boundary"}]}}"""
        val output = fixture(report).stream(request) {}
        val diagnostic = output.fields.objects("diagnostics").single()
        assertEquals("openai_input_transformations", diagnostic.string("type"))
        val removal = diagnostic.getValue("details").jsonObject.objects("transformations").single()
        assertEquals("rs", removal.string("id"))
        assertEquals("prefix_mismatch", removal.string("reason"))
        assertFalse("private" in diagnostic.toString())
    }
}
