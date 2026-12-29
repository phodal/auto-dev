package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.CompactionPolicy
import cc.unitmesh.autodev.coding.NavigationOptions
import cc.unitmesh.autodev.coding.compaction.Summarizer
import cc.unitmesh.autodev.coding.nested.currentNestedToolScope
import cc.unitmesh.autodev.coding.session.SessionManager
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class ExecutionHostTest {
    private val model = Model("fixture", "local", "test")
    private val binding = ExecutionBinding("owner", "session", "laptop", "/workspace")
    private val session = SessionManager.inMemory(binding.workspace, binding.sessionId)
    private val allow = Authorizer { Permission.Allow }

    private fun answer(text: String) = Message.assistant(model, listOf(textBlock(text)))
    private fun op(target: String) = ToolCall("call-1", "change", buildJsonObject { put("target", target) })
    private fun change(execute: suspend (JsonObject) -> ToolResult) = AgentTool(
        ToolDeclaration("change", "write", Json.parseToJsonElement(
            """{"type":"object","properties":{"target":{"type":"string"}},"required":["target"]}"""
        ).jsonObject),
        ExecutionMode.SEQUENTIAL
    ) { _, args, _, _ -> execute(args) }

    @Test fun authorizationSeesFinalArgumentsAndDenialDoesNotCreateAnIntent() = runTest {
        var executed = false
        val seen = mutableListOf<Operation>()
        val script = ArrayDeque(listOf(
            Message.assistant(model, listOf(op("safe").fields), StopReason.TOOL_USE), answer("done")
        ))
        val host = ExecutionHost(
            binding, session, model, ModelStream { _, _ -> script.removeFirst() },
            listOf(Registration(change { executed = true; ToolResult.text("bad") }, Effect.WRITE, "1")),
            Authorizer { seen.add(it); Permission.Deny("denied by host") },
            hooks = ToolHooks(before = { BeforeTool(arguments = op("changed").arguments) })
        )
        val run = host.prompt("please change")
        val operation = seen.single()
        assertEquals("changed", operation.arguments.string("target"))
        assertEquals(binding, operation.binding)
        assertEquals(run.attempt.id, operation.key.attemptId)
        assertFalse(executed)
        assertEquals(Receipt.Missing, host.receipts.lookup(operation))
        val result = run.messages.single { it.role == "toolResult" }
        assertEquals("denied by host", result.text)
        assertEquals(JsonPrimitive(true), result.fields["isError"])
    }

    @Test fun nestedWritesRequireSeparateApprovalAndReceiptsInTheSameAttempt() = runTest {
        val seen = mutableListOf<Operation>()
        val events = mutableListOf<JsonObject>()
        val parents = mutableListOf<String?>()
        val writes = mutableListOf<String>()
        val parent = AgentTool(ToolDeclaration("parent", "parent", buildJsonObject {})) { _, _, _, _ ->
            val scope = currentNestedToolScope()
            val denied = scope.executeTool("change", op("blocked").arguments)
            val allowed = scope.executeTool("change", op("ok").arguments)
            ToolResult.text(denied.message().text + " / " + allowed.message().text)
        }
        val call = ToolCall("root", "parent", buildJsonObject {})
        val script = ArrayDeque(listOf(
            Message.assistant(model, listOf(call.fields), StopReason.TOOL_USE), answer("done")
        ))
        val host = ExecutionHost(
            binding, session, model, ModelStream { _, _ -> script.removeFirst() },
            listOf(
                Registration(parent, Effect.READ, "1"),
                Registration(change { writes.add(it.getValue("target").jsonPrimitive.content); ToolResult.text("done") },
                    Effect.WRITE, "2")
            ),
            Authorizer {
                assertFailsWith<IllegalStateException> { currentNestedToolScope() }
                seen.add(it)
                if (it.arguments.string("target") == "blocked") Permission.Deny("denied") else Permission.Allow
            },
            hooks = ToolHooks(before = { parents.add(it.parentToolCallId); null })
        )
        host.subscribe { event, _ -> if (event is AgentEvent.ToolEvent) events.add(event.toJson()) }
        val run = host.prompt("run")
        assertEquals("denied / done", run.messages.single { it.role == "toolResult" }.text)
        assertEquals(listOf("ok"), writes)
        assertEquals(listOf(null, "root", "root"), parents)
        assertEquals(listOf("root", "root/1", "root/2"), seen.map { it.key.callId })
        assertTrue(seen.all { it.key.attemptId == run.attempt.id && it.binding == binding })
        assertEquals(Receipt.Missing, host.receipts.lookup(seen[1]))
        assertIs<Receipt.Completed>(host.receipts.lookup(seen[2]))
        assertEquals(listOf(null, "root", "root", "root", "root", null), events.map { it.string("parentToolCallId") })
        host.close()
    }

    @Test fun repeatedIntentReturnsResultAndRebindingFailsClosed() = runTest {
        var executions = 0
        val registration = Registration(change { executions++; ToolResult.text("ok") }, Effect.WRITE, "v1")
        val store = MemoryReceiptStore()
        val first = registration.bind(binding, allow, store) { "same-attempt" }
        val call = op("same-path")
        suspend fun invoke(tool: AgentTool, input: ToolCall = call) = runToolCall(
            input, Message.assistant(model, listOf(input.fields)), AgentContext(tools = listOf(tool))
        )
        assertEquals("ok", invoke(first).message().text)
        assertEquals("ok", invoke(first).message().text)
        assertTrue(invoke(first, op("other-path")).isError)
        val other = registration.bind(binding.copy(target = "different"), allow, store) { "same-attempt" }
        assertTrue(invoke(other).isError)
        val differentUser = registration.bind(binding.copy(principal = "someone"), allow, store) { "same-attempt" }
        assertTrue(invoke(differentUser).isError)
        assertEquals(1, executions)
    }

    @Test fun lostWriteAcknowledgementRequiresReconciliation() = runTest {
        var runs = 0
        val effect = change { runs++; error("Lost connection") }
        val tool = Registration(effect, Effect.WRITE, "1").bind(binding, allow, MemoryReceiptStore()) { "attempt" }
        val call = op("a")
        val assistant = Message.assistant(model, listOf(call.fields))
        val ctx = AgentContext(tools = listOf(tool))
        assertContains(runToolCall(call, assistant, ctx).message().text, "Lost connection")
        assertContains(runToolCall(call, assistant, ctx).message().text, "outcome unknown")
        assertEquals(1, runs)
    }

    @Test fun sendNowWaitsForTheObservedRunAndRejectsStaleControls() = runTest {
        val started = CompletableDeferred<Unit>()
        val exiting = CompletableDeferred<Unit>()
        val canExit = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val accepted = CompletableDeferred<Unit>()
        var requests = 0
        val host = ExecutionHost(binding, session, model, ModelStream { request, _ ->
            if (++requests == 1) {
                started.complete(Unit)
                request.signal.awaitAbort()
                Message.assistant(model, emptyList(), StopReason.ABORTED)
            } else {
                assertFalse(request.messages.any { it.text == "still pending" || it.text == "deferred" })
                secondStarted.complete(Unit)
                accepted.await()
                answer("second run")
            }
        }, emptyList(), allow)
        host.subscribe { event, signal ->
            if (event is AgentEvent.AgentEnd && signal.aborted) {
                exiting.complete(Unit)
                canExit.await()
            }
        }
        val first = async { host.prompt("first") }
        started.await()
        val observed = assertNotNull(host.attempts.value)
        assertFailsWith<IllegalArgumentException> { host.sendNow(observed, "unconfirmed", false) }
        assertFalse(host.stop(observed.copy(id = "stale")))
        assertFalse(host.steer(observed.copy(id = "stale"), "wrong run"))
        assertTrue(host.steer(observed, "still pending"))
        assertTrue(host.followUp(observed, "deferred"))
        val next = async { host.sendNow(observed, "next", true) }
        exiting.await()
        assertFalse(secondStarted.isCompleted)
        assertFailsWith<IllegalStateException> { host.prompt("overtake") }
        canExit.complete(Unit)
        secondStarted.await()
        val stopped = first.await()
        assertTrue(stopped.aborted)
        assertEquals("still pending", stopped.pendingSteering.single().text)
        assertEquals("deferred", stopped.pendingFollowUps.single().text)
        assertNotEquals(observed, host.attempts.value)
        assertFalse(host.stop(observed))
        assertFalse(host.followUp(observed, "stale follow-up"))
        accepted.complete(Unit)
        assertEquals("second run", next.await().messages.last().text)
        assertNull(host.attempts.value)
        assertEquals(2, requests)
    }

    @Test fun branchChangesShareAttemptOwnershipAndCannotAcceptPrompts() = runTest {
        val target = session.appendMessage(Message.user("first").fields)
        val previous = session.appendMessage(answer("reply").fields)
        val started = CompletableDeferred<Unit>()
        val host = ExecutionHost(binding, session, model, ModelStream { _, _ -> fail("No model") },
            emptyList(), allow, compaction = CompactionPolicy(Summarizer { _, _ ->
                started.complete(Unit)
                awaitCancellation()
            }))
        val navigation = async { host.navigateTree(target, NavigationOptions(summarize = true)) }
        started.await()
        val attempt = assertNotNull(host.attempts.value)
        assertFalse(host.steer(attempt, "interrupt"))
        assertFalse(host.followUp(attempt, "queue"))
        assertFailsWith<IllegalStateException> { host.sendNow(attempt, "replace", true) }
        assertFailsWith<IllegalStateException> { host.prompt("new turn") }
        assertFailsWith<IllegalStateException> { host.compact() }
        assertTrue(host.stop(attempt))
        assertTrue(navigation.await().aborted)
        assertEquals(previous, host.leafId)
        assertEquals("first", host.navigateTree(target).editorText)
        assertNull(host.leafId)
        assertTrue(host.state.messages.isEmpty())
        assertEquals(1, host.tree().size)
        assertNull(host.attempts.value)
        host.close()
    }

    @Test fun cannotOpenASessionWithADifferentWorkspace() {
        assertFailsWith<IllegalArgumentException> {
            ExecutionHost(binding.copy(workspace = "/other"), session, model,
                ModelStream { _, _ -> error("Unexpected request") }, emptyList(), allow)
        }
    }
}
