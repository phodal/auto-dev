package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class AgentLoopTest {
    private val model = Model("test", "local", "fixture")
    private val schema = Json.parseToJsonElement(
        """{"type":"object","properties":{"n":{"type":"integer"}},"required":["n"]}"""
    ).jsonObject
    private val declaration = ToolDeclaration("count", "test counter", schema)

    private fun call(id: String, n: String = "1") =
        ToolCall(id, "count", buildJsonObject { put("n", n) })

    private fun use(vararg calls: ToolCall, reason: StopReason = StopReason.TOOL_USE) =
        Message.assistant(model, calls.map { it.fields }, reason)

    private fun answer(text: String) = Message.assistant(model, listOf(textBlock(text)))
    private fun returns(vararg responses: Message): ModelStream {
        val script = ArrayDeque(responses.asList())
        return ModelStream { _, _ -> script.removeFirst() }
    }

    @Test fun parallelCompletionPreservesResultOrderAndFreezesTheCallTranscript() = runTest {
        val prepared = mutableListOf<String>()
        val events = mutableListOf<AgentEvent>()
        val both = CompletableDeferred<Unit>()
        val tool = AgentTool(declaration) { id, args, _, update ->
            assertEquals(listOf("a", "b"), prepared)
            assertEquals(JsonPrimitive(1), args["n"])
            if (id == "a") both.await()
            update(ToolResult.text("partial $id"))
            ToolResult.text("done $id")
        }
        val config = LoopConfig(
            model, returns(use(call("a"), call("b")), answer("done")),
            hooks = ToolHooks(before = { prepared.add(it.call.id); null })
        )
        val messages = runAgentLoop(listOf(Message.user("run")), AgentContext(tools = listOf(tool)), config) {
            events.add(it)
            if (it is AgentEvent.ToolEnd && it.outcome.call.id == "b") both.complete(Unit)
        }
        assertEquals(listOf("b", "a"), events.filterIsInstance<AgentEvent.ToolEnd>().map { it.outcome.call.id })
        assertEquals(listOf("done a", "done b"), messages.filter { it.role == "toolResult" }.map { it.text })
        assertEquals(JsonPrimitive("1"), messages.first { it.role == "assistant" }.calls.first().arguments["n"])
        assertEquals(2, events.filterIsInstance<AgentEvent.ToolUpdate>().size)
        assertEquals(messages, assertIs<AgentEvent.AgentEnd>(events.last()).messages)
    }

    @Test fun truncatedCallsCannotRunEvenWithWellFormedArguments() = runTest {
        var executions = 0
        val tool = AgentTool(declaration) { _, _, _, _ -> executions++; ToolResult.text("unexpected") }
        val config = LoopConfig(model, returns(use(call("a"), call("b"), reason = StopReason.LENGTH), answer("fixed")))
        val added = runAgentLoop(listOf(Message.user("act")), AgentContext(tools = listOf(tool)), config)
        val results = added.filter { it.role == "toolResult" }
        assertEquals(0, executions)
        assertEquals(2, results.size)
        assertTrue(results.all { it.fields["isError"] == JsonPrimitive(true) && "token limit" in it.text })
    }

    @Test fun abortDuringParallelPreparationSettlesAllIdsWithoutSideEffects() = runTest {
        val signal = AbortSignal()
        val hooks = ToolHooks(before = { if (it.call.id == "b") signal.abort(); null })
        var executed = false
        val tool = AgentTool(declaration) { _, _, _, _ -> executed = true; ToolResult.text("ran") }
        val config = LoopConfig(
            model, returns(use(call("a"), call("b"), call("c"))), hooks = hooks,
            finishTurn = { _, _ -> TurnAction.END }
        )
        val results = runAgentLoop(emptyList(), AgentContext(tools = listOf(tool)), config, signal)
            .filter { it.role == "toolResult" }
        assertFalse(executed)
        assertEquals(listOf("a", "b", "c"), results.map { it.fields.string("toolCallId") })
        assertTrue(results.all { it.text == "Operation aborted" && "durationMs" !in it.fields })
    }

    @Test fun invalidAndBlockedCallsSkipExecutionAndAfterHooks() = runTest {
        val observed = mutableListOf<String>()
        val hooks = ToolHooks(
            before = { observed.add("before"); BeforeTool(block = true, reason = "denied", terminate = true) },
            after = { _, _ -> observed.add("after"); null }
        )
        val tool = AgentTool(declaration) { _, _, _, _ -> observed.add("run"); ToolResult.text("bad") }
        val context = AgentContext(tools = listOf(tool))
        val bad = call("a", "invalid")
        assertTrue(runToolCall(bad, use(bad), context, hooks = hooks).isError)
        assertTrue(observed.isEmpty())
        val valid = call("b")
        val denied = runToolCall(valid, use(valid), context, hooks = hooks)
        assertEquals(listOf("before"), observed)
        assertTrue(denied.isError && denied.result.terminate)
        assertEquals("denied", denied.message().text)
        assertNull(denied.durationMs)
    }

    @Test fun steeringIsPolledAtTurnBoundariesAndFollowUpWaitsForNaturalStop() = runTest {
        val seen = mutableListOf<List<String>>()
        val agent = Agent(LoopConfig(model, ModelStream { request, _ ->
            seen.add(request.messages.filter { it.role == "user" }.map { it.text })
            answer("turn ${seen.size}")
        }))
        agent.steer(Message.user("first"))
        agent.steer(Message.user("second"))
        agent.followUp(Message.user("last"))
        agent.prompt("start")
        assertEquals(listOf(
            listOf("start", "first"), listOf("start", "first", "second"), listOf("start", "first", "second", "last")
        ), seen)
        assertFalse(agent.hasQueuedMessages())
    }

    @Test fun listenersAreAwaitedIncludingTheLastAndCancellationReleasesTheLease() = runTest {
        val barrier = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val agent = Agent(LoopConfig(model, returns(answer("ok"), answer("next"))))
        val unsubscribe = agent.subscribe { event, _ ->
            if (event is AgentEvent.AgentEnd) {
                entered.complete(Unit)
                barrier.await()
            }
        }
        val run = async { agent.prompt("first") }
        entered.await()
        val idle = async(start = CoroutineStart.UNDISPATCHED) { agent.waitForIdle() }
        assertFalse(idle.isCompleted)
        assertTrue(agent.state.isStreaming)
        assertFailsWith<IllegalStateException> { agent.prompt("conflict") }
        assertFailsWith<IllegalStateException> { agent.reset() }
        run.cancelAndJoin()
        idle.await()
        assertFalse(agent.state.isStreaming)
        unsubscribe()
        assertEquals("next", agent.prompt("again").last().text)
    }

    @Test fun listenerFailureDoesNotBecomeAFabricatedProviderResponse() = runTest {
        val agent = Agent(LoopConfig(model, returns(answer("ok"))))
        agent.subscribe { event, _ -> if (event is AgentEvent.MessageEnd) error("disk full") }
        assertFailsWith<IllegalStateException> { agent.prompt("go") }
        assertEquals(listOf("user"), agent.state.messages.map { it.role })
        assertFalse(agent.state.isStreaming)
    }

    @Test fun customRolesAreTransformedBeforeTheProviderBoundary() = runTest {
        val custom = Message(buildJsonObject { put("role", "private"); put("content", "sensitive") })
        val source = listOf(custom, Message.user("hello"))
        val config = LoopConfig(
            model,
            ModelStream { request, emit ->
                assertEquals(listOf("public", "hello"), request.messages.map { it.text })
                val reply = answer("answer")
                emit(AssistantFrame("start", reply))
                emit(AssistantFrame("text_delta", reply))
                reply
            },
            transformContext = { original, _ -> listOf(Message.user("public")) + original }
        )
        val events = mutableListOf<AgentEvent>()
        val added = runAgentLoopContinue(AgentContext(source), config) { events.add(it) }
        assertEquals("answer", added.single().text)
        assertEquals(2, source.size)
        assertEquals(1, events.filterIsInstance<AgentEvent.MessageStart>().size)
        assertEquals(1, events.filterIsInstance<AgentEvent.MessageUpdate>().size)
        assertEquals(1, events.filterIsInstance<AgentEvent.MessageEnd>().size)
    }
}
