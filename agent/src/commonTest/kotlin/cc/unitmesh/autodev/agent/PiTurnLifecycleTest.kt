package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class PiTurnLifecycleTest {
    private val model = Model("test", "local", "fixture")
    private val schema = buildJsonObject { put("type", "object") }
    private val echo = ToolDeclaration("echo", "Echo", schema)

    private fun answer(text: String) = Message.assistant(model, listOf(textBlock(text)))
    private fun use(vararg calls: ToolCall) = Message.assistant(model, calls.map { it.fields }, StopReason.TOOL_USE)
    private fun call(id: String, name: String = "echo") = ToolCall(id, name, buildJsonObject {})
    private fun returns(vararg responses: Message): ModelStream {
        val script = ArrayDeque(responses.asList())
        return ModelStream { _, _ -> script.removeFirst() }
    }
    private fun users(messages: List<Message>) = messages.filter { it.role == "user" }.map { it.text }
    private fun loadout(messages: List<Message>) = messages.filter { it.role == "system" }.flatMap { message ->
        listOf(
            "+" + message.fields.objects("toolsAdded").joinToString(",") { it.string("name").orEmpty() },
            "-" + message.fields.objects("toolsRemoved").joinToString(",") { it.string("name").orEmpty() }
        )
    }
    private fun toolResult(id: String, name: String, text: String) = Message(buildJsonObject {
        put("role", "toolResult")
        put("toolCallId", id)
        put("toolName", name)
        put("content", JsonArray(listOf(textBlock(text))))
        put("isError", false)
        put("timestamp", 1)
    })

    @Test fun transformContextRunsBeforeConvertToLlm() = runTest {
        val history = listOf(
            Message.user("old message 1"), answer("old response 1"),
            Message.user("old message 2"), answer("old response 2")
        )
        val order = mutableListOf<String>()
        var transformed = emptyList<Message>()
        var converted = emptyList<Message>()
        val config = LoopConfig(
            model, returns(answer("Response")),
            transformContext = { messages, _ ->
                order += "transform"
                messages.takeLast(2).also { transformed = it }
            },
            convertToLlm = { messages ->
                order += "convert"
                messages.filter { it.role == "user" || it.role == "assistant" || it.role == "toolResult" }
                    .also { converted = it }
            }
        )
        runAgentLoop(listOf(Message.user("new message")), AgentContext(history), config)
        assertEquals(listOf("transform", "convert"), order)
        assertEquals(listOf("old response 2", "new message"), transformed.map { it.text })
        assertEquals(transformed, converted)
    }

    @Test fun steeringWaitsUntilTheWholeToolBatchCompletes() = runTest {
        val executed = mutableListOf<String>()
        val valueSchema = Json.parseToJsonElement(
            """{"type":"object","properties":{"value":{"type":"string"}},"required":["value"]}"""
        ).jsonObject
        val tool = AgentTool(echo.copy(parameters = valueSchema)) { _, args, _, _ ->
            executed += args.getValue("value").jsonPrimitive.content
            ToolResult.text("ok")
        }
        val interrupt = Message.user("interrupt")
        var delivered = false
        var sawInterrupt = false
        var requests = 0
        val events = mutableListOf<AgentEvent>()
        val config = LoopConfig(
            model,
            ModelStream { request, _ ->
                requests++
                if (requests == 1) use(
                    ToolCall("tool-1", "echo", buildJsonObject { put("value", "first") }),
                    ToolCall("tool-2", "echo", buildJsonObject { put("value", "second") })
                ) else {
                    sawInterrupt = users(request.messages).contains("interrupt")
                    answer("done")
                }
            },
            toolExecution = ExecutionMode.SEQUENTIAL,
            steering = {
                if (executed.isNotEmpty() && !delivered) {
                    delivered = true
                    listOf(interrupt)
                } else emptyList()
            }
        )
        runAgentLoop(listOf(Message.user("start")), AgentContext(tools = listOf(tool)), config) { events += it }
        assertEquals(listOf("first", "second"), executed)
        val sequence = events.filterIsInstance<AgentEvent.MessageStart>().mapNotNull { event ->
            when (event.message.role) {
                "toolResult" -> "tool:${event.message.fields.string("toolCallId")}"
                "user" -> event.message.text
                else -> null
            }
        }
        assertTrue(sequence.indexOf("tool:tool-1") < sequence.indexOf("interrupt"))
        assertTrue(sequence.indexOf("tool:tool-2") < sequence.indexOf("interrupt"))
        assertTrue(sawInterrupt)
        assertEquals(2, requests)
    }

    @Test fun mixedTerminateBatchContinuesWhenAnyResultDoesNotTerminate() = runTest {
        val executed = mutableListOf<String>()
        val tool = AgentTool(echo) { id, _, _, _ ->
            executed += id
            ToolResult(buildJsonObject {
                put("content", JsonArray(listOf(textBlock(id))))
                put("terminate", id == "tool-1")
            })
        }
        var requests = 0
        val config = LoopConfig(model, ModelStream { _, _ ->
            requests++
            if (requests == 1) use(call("tool-1"), call("tool-2")) else answer("done")
        })
        val messages = runAgentLoop(listOf(Message.user("echo both")), AgentContext(tools = listOf(tool)), config)
        assertEquals(listOf("tool-1", "tool-2"), executed.sorted())
        assertEquals(2, requests)
        assertEquals("done", messages.last().text)
    }

    @Test fun oneTerminatingBlockedCallDoesNotStopAMixedBatch() = runTest {
        val executed = mutableListOf<String>()
        val valueSchema = Json.parseToJsonElement(
            """{"type":"object","properties":{"value":{"type":"string"}},"required":["value"]}"""
        ).jsonObject
        val tool = AgentTool(echo.copy(parameters = valueSchema)) { _, args, _, _ ->
            executed += args.getValue("value").jsonPrimitive.content
            ToolResult.text("ok")
        }
        var requests = 0
        val config = LoopConfig(
            model,
            ModelStream { _, _ ->
                requests++
                if (requests == 1) use(
                    ToolCall("tool-1", "echo", buildJsonObject { put("value", "first") }),
                    ToolCall("tool-2", "echo", buildJsonObject { put("value", "second") })
                ) else answer("done")
            },
            hooks = ToolHooks(before = {
                if (it.arguments.string("value") == "first") BeforeTool(block = true, reason = "Blocked first", terminate = true)
                else null
            })
        )
        runAgentLoop(listOf(Message.user("echo both")), AgentContext(tools = listOf(tool)), config)
        assertEquals(listOf("second"), executed)
        assertEquals(2, requests)
    }

    @Test fun prepareRequestDoesNotRepollSteeringQueuedDuringPreparation() = runTest {
        val queued = mutableListOf<Message>()
        val late = Message.user("late steering")
        val included = mutableListOf<Boolean>()
        var preparations = 0
        var polls = 0
        val config = LoopConfig(
            model,
            ModelStream { request, _ ->
                included += request.messages.any { it.role == "user" && it.text == "late steering" }
                answer("done")
            },
            steering = { polls++; queued.toList().also { queued.clear() } },
            prepareRequest = { _, _, _, _ ->
                preparations++
                if (preparations == 1) queued += late
                null
            }
        )
        runAgentLoop(listOf(Message.user("run")), AgentContext(), config)
        assertEquals(listOf(false, true), included)
        assertEquals(2, preparations)
        assertEquals(3, polls)
    }

    @Test fun invalidResumeKeepsQueuedInputAndIdleState() = runTest {
        for (agent in listOf(
            Agent(LoopConfig(model, returns(answer("unused")))),
            Agent(LoopConfig(model, returns(answer("unused"))), systemPrompt = "only a prompt")
        )) {
            val steering = Message.user("steering")
            val followUp = Message.user("follow-up")
            agent.steer(steering)
            agent.followUp(followUp)
            val failure = assertFailsWith<IllegalArgumentException> { agent.resume() }
            assertEquals("No messages to continue from", failure.message)
            assertEquals(listOf("steering"), agent.peekQueuedMessages().map { it.text })
            agent.clearSteeringQueue()
            assertEquals(listOf("follow-up"), agent.peekQueuedMessages().map { it.text })
            assertFalse(agent.state.isStreaming)
            assertNull(agent.signal)
        }
    }

    @Test fun continuationFromANonAssistantTailDefersFollowUpAndKeepsSteeringFirst() = runTest {
        val tails = listOf(
            listOf(Message.user("existing user")),
            listOf(
                Message.user("existing user"),
                use(call("call-1", "noop")),
                toolResult("call-1", "noop", "done")
            )
        )
        for (messages in tails) {
            val requests = mutableListOf<List<String>>()
            val agent = Agent(LoopConfig(model, ModelStream { request, _ ->
                requests += users(request.messages)
                answer("done")
            }), messages = messages)
            agent.followUp(Message.user("follow-up"))
            agent.resume()
            assertEquals(2, requests.size)
            assertFalse(requests[0].contains("follow-up"))
            assertTrue(requests[1].contains("follow-up"))
        }

        val requests = mutableListOf<List<String>>()
        val agent = Agent(LoopConfig(model, ModelStream { request, _ ->
            requests += users(request.messages)
            answer("done")
        }), messages = listOf(Message.user("existing")))
        agent.steer(Message.user("steering"))
        agent.followUp(Message.user("follow-up"))
        agent.resume()
        assertEquals(2, requests.size)
        assertTrue(requests[0].contains("steering"))
        assertFalse(requests[0].contains("follow-up"))
        assertTrue(requests[1].contains("follow-up"))
    }

    @Test fun resetRestoresTheTranscriptBaseline() {
        val tool = AgentTool(echo) { _, _, _, _ -> ToolResult.text("echo") }
        val agent = Agent(
            LoopConfig(model, returns(answer("unused"))),
            messages = listOf(Message.user("old")),
            tools = listOf(tool),
            systemPrompt = "You are helpful."
        )
        agent.reset()
        assertEquals(1, agent.state.messages.size)
        val initial = agent.state.messages.single()
        assertEquals("system", initial.role)
        assertEquals("You are helpful.", initial.text)
        assertEquals(listOf("echo"), initial.fields.objects("toolsAdded").map { it.string("name") })
        assertEquals(listOf(tool), agent.state.tools)
    }

    @Test fun toolLoadoutChangesAreDeclaredBeforeTheNextRequest() = runTest {
        val first = AgentTool(ToolDeclaration("first", "first tool", schema)) { _, _, _, _ -> ToolResult.text("first") }
        val second = AgentTool(ToolDeclaration("second", "second tool", schema)) { _, _, _, _ -> ToolResult.text("second") }
        val requests = mutableListOf<List<String>>()
        val agent = Agent(
            LoopConfig(model, ModelStream { request, _ ->
                requests += loadout(request.messages)
                answer("done")
            }),
            tools = listOf(first),
            systemPrompt = "You are helpful."
        )
        agent.prompt("one")
        agent.replaceTools(listOf(second))
        agent.prompt("two")
        agent.prompt("three")
        assertEquals(
            listOf(
                listOf("+first", "-"),
                listOf("+first", "-", "+second", "-first"),
                listOf("+first", "-", "+second", "-first")
            ),
            requests
        )
        val update = agent.state.messages.single { it.role == "system" && "toolsRemoved" in it.fields }
        assertEquals(listOf("second"), update.fields.objects("toolsAdded").map { it.string("name") })
        assertEquals(listOf("first"), update.fields.objects("toolsRemoved").map { it.string("name") })
        val initial = agent.state.messages.first()
        assertFalse("execute" in initial.fields.getValue("toolsAdded").jsonArray.first().jsonObject)
    }

    @Test fun missingToolUsesCustomErrorThenDefaultNotFound() = runTest {
        val tool = AgentTool(echo) { _, _, _, _ -> ToolResult.text("echo") }
        val assistant = use(call("a", "hidden"))
        val hooks = ToolHooks(missing = { if (it.name == "hidden") "Call hidden from a script" else null })
        val hidden = runToolCall(call("a", "hidden"), assistant, AgentContext(tools = listOf(tool)), hooks = hooks)
        val missing = runToolCall(call("b", "missing"), use(call("b", "missing")), AgentContext(tools = listOf(tool)), hooks = hooks)
        assertTrue(hidden.isError)
        assertEquals("Call hidden from a script", hidden.message().text)
        assertTrue(missing.isError)
        assertEquals("Tool missing not found", missing.message().text)
        assertNull(hidden.durationMs)
        assertNull(missing.durationMs)
    }

    @Test fun afterToolCallReplacesOrDropsStructuredContent() = runTest {
        val tool = AgentTool(echo) { _, _, _, _ ->
            ToolResult(buildJsonObject {
                put("content", JsonArray(listOf(textBlock("original"))))
                put("structuredContent", buildJsonObject { put("value", "original") })
                put("details", buildJsonObject { put("note", "kept") })
            })
        }
        val redacted = JsonArray(listOf(textBlock("redacted")))
        val overrides = listOf(
            buildJsonObject { put("content", redacted) },
            buildJsonObject { put("structuredContent", buildJsonObject { put("value", "replaced") }) },
            buildJsonObject {
                put("content", redacted)
                put("structuredContent", buildJsonObject { put("value", "both") })
            },
            buildJsonObject { put("details", buildJsonObject { put("note", "kept") }) }
        )
        val seen = overrides.map { override ->
            runToolCall(call("x"), use(call("x")), AgentContext(tools = listOf(tool)), hooks = ToolHooks(after = { _, _ -> override }))
                .result.fields["structuredContent"]
        }
        assertEquals(
            listOf(
                null,
                buildJsonObject { put("value", "replaced") },
                buildJsonObject { put("value", "both") },
                buildJsonObject { put("value", "original") }
            ),
            seen
        )
    }
}
