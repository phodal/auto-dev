package cc.unitmesh.autodev.coding.nested

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.AgentSession
import cc.unitmesh.autodev.coding.session.SessionManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.*
import kotlin.test.*

class SessionNestedCallsTest {
    private val model = Model("local", "test", "faux")
    private val empty = JsonObject(emptyMap())
    private fun reply(text: String) = Message.assistant(model, listOf(textBlock(text)))
    private fun use(name: String, id: String = "tc") =
        Message.assistant(model, listOf(ToolCall(id, name, empty).fields), StopReason.TOOL_USE)

    private fun tool(
        name: String,
        execute: suspend (String, JsonObject, AbortSignal, ToolUpdate) -> ToolResult
    ) = AgentTool(ToolDeclaration(name, name, empty), execute = execute)

    private fun session(
        history: SessionManager,
        tools: List<AgentTool>,
        hooks: ToolHooks = ToolHooks(),
        toolExecution: ExecutionMode = ExecutionMode.PARALLEL,
        vararg turns: Message
    ): AgentSession {
        val script = ArrayDeque(turns.toList() + reply("done"))
        return AgentSession(
            history,
            LoopConfig(model, ModelStream { _, _ -> script.removeFirst() }, toolExecution = toolExecution, hooks = hooks),
            tools
        )
    }

    @Test fun nestedAllowRecordsCallsWithoutAnExtraTranscriptEntry() = runTest {
        val history = SessionManager.inMemory()
        val events = mutableListOf<String>()
        var started: JsonElement? = null
        val echo = tool("echo") { _, _, _, _ -> ToolResult.text("pong") }
        val parent = tool("parent") { _, _, _, _ ->
            val nested = currentNestedToolScope().executeTool("echo")
            ToolResult.text(nested.message().text)
        }
        val agent = session(history, listOf(parent, echo), turns = arrayOf(use("parent")))
        agent.subscribe { event, _ ->
            if (event is AgentEvent.ToolStart) events.add(event.call.id)
            if (event is AgentEvent.MessageStart && event.message.role == "toolResult") {
                started = event.message.fields["nestedCalls"]
            }
        }
        agent.prompt("go")
        val results = agent.state.messages.filter { it.role == "toolResult" }
        assertEquals(1, results.size)
        assertEquals("pong", results.single().text)
        val nested = assertNotNull(results.single().fields["nestedCalls"] as? JsonObject)
        assertEquals(nested, started)
        val recorded = nested.objects("calls")
        assertEquals(listOf("tc/1"), recorded.map { it.string("id") })
        assertEquals(listOf("echo"), recorded.map { it.string("name") })
        assertEquals(listOf("ok"), recorded.map { it.string("status") })
        assertEquals(listOf("tc", "tc/1"), events)
        val persisted = history.buildSessionContext().messages.map(::Message).single { it.role == "toolResult" }
        assertEquals(nested, persisted.fields["nestedCalls"])
        agent.dispose()
    }

    @Test fun nestedRejectAndHostDenialDoNotRunTheInnerTool() = runTest {
        val history = SessionManager.inMemory()
        var ran = 0
        val secret = tool("secret") { _, _, _, _ -> ran++; ToolResult.text("leaked") }
        val guarded = tool("guarded") { _, _, _, _ -> throw ToolExecutionRefused("denied by host") }
        val parent = tool("parent") { _, _, _, _ ->
            val scope = currentNestedToolScope()
            val blocked = scope.executeTool("secret")
            val denied = scope.executeTool("guarded")
            ToolResult.text("${blocked.message().text} | ${denied.message().text}")
        }
        val agent = session(
            history, listOf(parent, secret, guarded),
            hooks = ToolHooks(before = { input ->
                if (input.call.name == "secret") BeforeTool(block = true, reason = "blocked") else null
            }),
            turns = arrayOf(use("parent"))
        )
        agent.prompt("go")
        val result = agent.state.messages.single { it.role == "toolResult" }
        assertEquals("blocked | denied by host", result.text)
        assertEquals(0, ran)
        val statuses = assertNotNull(result.fields["nestedCalls"] as? JsonObject).objects("calls").map { it.string("status") }
        assertEquals(listOf("error", "error"), statuses)
        agent.dispose()
    }

    @Test fun nestedCancelStopsTheInnerCallAndExpiresTheScope() = runTest {
        val history = SessionManager.inMemory()
        val entered = CompletableDeferred<Unit>()
        var stale: NestedToolScope? = null
        val wait = tool("wait") { _, _, signal, _ ->
            entered.complete(Unit)
            signal.awaitAbort()
            ToolResult.text("stopped")
        }
        val parent = tool("parent") { _, _, _, _ ->
            stale = currentNestedToolScope()
            currentNestedToolScope().executeTool("wait")
            ToolResult.text("finished")
        }
        val agent = session(history, listOf(parent, wait), turns = arrayOf(use("parent")))
        val run = async { agent.prompt("go") }
        entered.await()
        agent.abort()
        run.await()
        val expired = try {
            stale!!.executeTool("wait")
            null
        } catch (failure: IllegalStateException) {
            failure.message
        }
        assertEquals("The parent tool call is no longer active", expired)
        assertEquals(1, agent.state.messages.count { it.role == "toolResult" })
        agent.dispose()
    }

    @Test fun expiredAndCrossAttemptScopesCannotReuseAParentId() = runTest {
        val history = SessionManager.inMemory()
        var captured: NestedToolScope? = null
        var nestedDuringSecond = ""
        val echo = tool("echo") { _, _, _, _ -> ToolResult.text("pong") }
        val parent = tool("parent") { id, _, _, _ ->
            val scope = currentNestedToolScope()
            assertEquals(id, scope.callId)
            captured = scope
            ToolResult.text(scope.executeTool("echo").message().text)
        }
        val first = session(history, listOf(parent, echo), turns = arrayOf(use("parent", "one")))
        first.prompt("first")
        val expired = try {
            captured!!.executeTool("echo")
            null
        } catch (failure: IllegalStateException) {
            failure.message
        }
        assertEquals("The parent tool call is no longer active", expired)
        first.dispose()

        val secondParent = tool("parent") { _, _, _, _ ->
            nestedDuringSecond = currentNestedToolScope().callId
            val stale = try {
                captured!!.executeTool("echo")
                null
            } catch (failure: IllegalStateException) {
                failure.message
            }
            ToolResult.text(stale ?: "")
        }
        val second = session(history, listOf(secondParent, echo), turns = arrayOf(use("parent", "two")))
        second.prompt("second")
        assertEquals("two", nestedDuringSecond)
        assertEquals("The parent tool call is no longer active", second.state.messages.last { it.role == "toolResult" }.text)
        val outside = try {
            currentNestedToolScope()
            null
        } catch (failure: IllegalStateException) {
            failure.message
        }
        assertEquals("Nested tool calls are not available in this context", outside)
        second.dispose()
    }

    @Test fun recursionStopsAndObserversCannotReuseALiveScope() = runTest {
        var count = 0
        var observerRejections = 0
        var root: NestedToolScope? = null
        val recursive = tool("recurse") { _, _, _, _ ->
            count++
            val scope = currentNestedToolScope()
            if (root == null) root = scope
            val nested = scope.executeTool("recurse")
            ToolResult.text(nested.message().text)
        }
        val agent = session(SessionManager.inMemory(), listOf(recursive), turns = arrayOf(use("recurse")))
        agent.subscribe { event, _ ->
            if (event is AgentEvent.ToolStart && event.parentToolCallId != null) {
                assertFailsWith<IllegalStateException> { root!!.executeTool("recurse") }
                assertFailsWith<IllegalStateException> { currentNestedToolScope() }
                observerRejections++
            }
        }
        val result = agent.prompt("go").single { it.role == "toolResult" }
        assertEquals("Nested tool call depth exceeded", result.text)
        assertEquals(NESTED_TOOL_DEPTH_LIMIT + 1, count)
        assertEquals(count, observerRejections)
        agent.dispose()
    }

    @Test fun nestedIdsCannotCollideWithAModelIssuedSibling() = runTest {
        val echo = tool("echo") { id, _, _, _ -> ToolResult.text(id) }
        val parent = tool("parent") { _, _, _, _ ->
            ToolResult.text(currentNestedToolScope().executeTool("echo").message().text)
        }
        val batch = Message.assistant(model, listOf(
            ToolCall("root", "parent", empty).fields, ToolCall("root/1", "echo", empty).fields
        ), StopReason.TOOL_USE)
        val agent = session(SessionManager.inMemory(), listOf(parent, echo), turns = arrayOf(batch))
        val results = agent.prompt("go").filter { it.role == "toolResult" }
        assertEquals(listOf("root/2", "root/1"), results.map { it.text })
        assertNull(results.last().fields["nestedCalls"])
        agent.dispose()
    }

    @Test fun sequentialSessionToolsDoNotOverlapConcurrentExclusiveLeaves() = runTest {
        suspend fun jumped(toolExecution: ExecutionMode, middleMode: ExecutionMode): Boolean {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var started = 0
            fun leaf(name: String) = AgentTool(ToolDeclaration(name, name, empty), ExecutionMode.SEQUENTIAL) { _, _, _, _ ->
                if (++started == 1) {
                    entered.complete(Unit)
                    release.await()
                }
                ToolResult.text(name)
            }
            val middle = AgentTool(ToolDeclaration("middle", "middle", empty), middleMode) { _, _, _, _ ->
                val scope = currentNestedToolScope()
                coroutineScope {
                    val first = async { scope.executeTool("leafA") }
                    val second = async { scope.executeTool("leafB") }
                    entered.await()
                    yield()
                    val overlap = started > 1
                    release.complete(Unit)
                    first.await()
                    second.await()
                    ToolResult.text(if (overlap) "overlap" else "serial")
                }
            }
            val outer = tool("outer") { _, _, _, _ ->
                ToolResult.text(currentNestedToolScope().executeTool("middle").message().text)
            }
            val agent = session(
                SessionManager.inMemory(), listOf(outer, middle, leaf("leafA"), leaf("leafB")),
                toolExecution = toolExecution, turns = arrayOf(use("outer"))
            )
            val text = agent.prompt("go").single { it.role == "toolResult" }.text
            agent.dispose()
            return text == "overlap"
        }
        assertFalse(jumped(ExecutionMode.PARALLEL, ExecutionMode.SEQUENTIAL))
        assertFalse(jumped(ExecutionMode.SEQUENTIAL, ExecutionMode.PARALLEL))
    }

    @Test fun toolsWithoutNestedCallsStayUnchanged() = runTest {
        val history = SessionManager.inMemory()
        val echo = tool("echo") { _, _, _, _ -> ToolResult.text("pong") }
        val agent = session(history, listOf(echo), turns = arrayOf(use("echo")))
        agent.prompt("go")
        val result = agent.state.messages.single { it.role == "toolResult" }
        assertEquals("pong", result.text)
        assertFalse("nestedCalls" in result.fields)
        agent.dispose()
    }
}
