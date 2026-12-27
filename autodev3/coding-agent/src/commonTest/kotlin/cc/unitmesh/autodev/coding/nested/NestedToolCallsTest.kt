package cc.unitmesh.autodev.coding.nested

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class NestedToolCallsTest {
    private val empty = JsonObject(emptyMap())
    private val assistant = Message.assistant(Model("test", "local", "test"), emptyList())

    private fun runner(
        vararg tools: AgentTool,
        sequential: Boolean = false,
        hooks: (String) -> ToolHooks = { ToolHooks() },
        emit: suspend (String, AgentEvent) -> Unit = { _, _ -> }
    ) = NestedToolCallRunner(AgentNestedToolCallHost(
        context = { AgentContext(listOf(assistant), tools.toList()) },
        sequential = { sequential }, hooks = hooks, onEvent = emit
    ))

    @Test fun eventsUpdatesAndOneShotRecord() = runTest {
        val events = mutableListOf<Pair<String, AgentEvent>>()
        val echo = AgentTool(ToolDeclaration("echo", "", empty)) { _, _, _, update ->
            update(ToolResult.text("partial"))
            ToolResult.text("ok")
        }
        val calls = runner(echo) { parent, event -> events.add(parent to event) }
        val args = buildJsonObject { put("a", 1) }
        val updates = mutableListOf<ToolResult>()
        val first = calls.execute("root", "echo", args) { updates.add(it) }
        val missing = calls.execute("root", "missing")
        assertEquals("root/1", first.call.id)
        assertEquals("root/2", missing.call.id)
        assertTrue(missing.isError)
        assertEquals(ToolResult.text("partial"), updates.single())
        assertEquals(listOf<AgentEvent>(
            AgentEvent.ToolStart(first.call), AgentEvent.ToolUpdate(first.call, updates.single()),
            AgentEvent.ToolEnd(first), AgentEvent.ToolStart(missing.call), AgentEvent.ToolEnd(missing)
        ), events.map { it.second })
        assertTrue(events.all { it.first == "root" })
        val summary = assertNotNull(calls.takeRecord("root"))
        assertNull(summary.usage)
        val snapshot = assertNotNull(summary.calls)
        assertEquals(JsonPrimitive(true), snapshot["complete"])
        val records = snapshot.objects("calls")
        assertEquals(listOf("ok", "error"), records.map { it.string("status") })
        assertEquals(args, records.first()["arguments"])
        assertEquals("Tool missing not found", records.last().string("error"))
        assertTrue(records.all { it.getValue("durationMs").jsonPrimitive.long >= 0 })
        assertNull(calls.takeRecord("root"))
        assertNull(calls.takeRecord("other"))
    }

    @Test fun validationSignalAndParentHooksControlExecution() = runTest {
        val schema = Json.parseToJsonElement(
            """{"type":"object","required":["n"],"properties":{"n":{"type":"integer"}}}"""
        ).jsonObject
        val executed = mutableListOf<JsonObject>()
        val tool = AgentTool(ToolDeclaration("write", "", schema)) { _, args, _, _ ->
            executed.add(args)
            ToolResult.text("ok")
        }
        val parents = mutableListOf<String>()
        val calls = runner(tool, hooks = { parent ->
            ToolHooks(before = {
                parents.add(parent)
                assertSame(assistant, it.assistant)
                assertEquals(JsonPrimitive(3), it.arguments["n"])
                BeforeTool(block = parent == "blocked", reason = "denied")
            }, after = { _, _ -> buildJsonObject { put("content", JsonArray(listOf(textBlock("reviewed")))) } })
        })
        val raw = buildJsonObject { put("n", "3") }
        assertTrue(calls.execute("root", "write").isError)
        val aborted = AbortSignal().apply { abort() }
        assertTrue(calls.execute("root", "write", raw, aborted).isError)
        assertEquals("denied", calls.execute("blocked", "write", raw).message().text)
        val result = calls.execute("root", "write", raw)
        assertEquals("reviewed", result.message().text)
        assertEquals(raw, result.call.arguments)
        assertEquals(JsonPrimitive(3), executed.single()["n"])
        assertEquals(listOf("blocked", "root"), parents)
        calls.clear()
        assertNull(calls.takeRecord("root"))
    }

    private fun usage(input: Int, provider: Boolean) = buildJsonObject {
        put("input", input)
        put("totalTokens", input)
        if (provider) put("reasoning", 1)
        putJsonObject("cost") {
            put("total", input * 0.001)
            put("totalFromProvider", provider)
        }
    }

    @Test fun sequentialDescendantsShareTheQueueAndRootUsage() = runTest {
        lateinit var calls: NestedToolCallRunner
        val parents = mutableListOf<String>()
        val leaf = AgentTool(ToolDeclaration("leaf", "", empty)) { _, _, _, _ ->
            ToolResult(buildJsonObject { put("usage", usage(10, true)) })
        }
        val middle = AgentTool(ToolDeclaration("middle", "", empty)) { id, _, signal, _ ->
            calls.execute(id, "leaf", signal = signal)
            ToolResult(buildJsonObject { put("usage", usage(5, false)) })
        }
        calls = runner(middle, leaf, sequential = true) { parent, event ->
            if (event is AgentEvent.ToolStart) parents.add(parent)
        }
        calls.execute("root", "middle")
        calls.execute("root", "leaf")
        assertEquals(listOf("root", "root/1", "root"), parents)
        assertNull(calls.takeRecord("root/1"))
        val summary = assertNotNull(calls.takeRecord("root"))
        val records = assertNotNull(summary.calls).objects("calls")
        assertEquals(listOf("root/1", "root/1/1", "root/2"), records.map { it.string("id") })
        val total = assertNotNull(summary.usage)
        assertEquals(JsonPrimitive(25), total["input"])
        assertEquals(JsonPrimitive(2), total["reasoning"])
        val cost = total.getValue("cost").jsonObject
        assertEquals(0.025, cost.getValue("total").jsonPrimitive.double, 1e-10)
        assertEquals(JsonPrimitive(false), cost["totalFromProvider"])
    }

    @Test fun serializationAppliesAcrossRootsOnlyWhenRequested() = runTest {
        suspend fun peak(mode: ExecutionMode, sequential: Boolean = false): Int {
            var active = 0
            var peak = 0
            val tool = AgentTool(ToolDeclaration("t", "", empty), mode) { _, _, _, _ ->
                peak = maxOf(peak, ++active)
                delay(5)
                active--
                ToolResult.text("done")
            }
            val calls = runner(tool, sequential = sequential)
            (1..3).map { async { calls.execute("root$it", "t") } }.awaitAll()
            return peak
        }
        assertEquals(1, peak(ExecutionMode.SEQUENTIAL))
        assertEquals(1, peak(ExecutionMode.PARALLEL, sequential = true))
        assertEquals(3, peak(ExecutionMode.PARALLEL))
    }

    @Test fun cancellationLeavesAnUnfinishedRecordAndReleasesTheQueue() = runTest {
        val entered = CompletableDeferred<Unit>()
        val wait = AgentTool(ToolDeclaration("wait", "", empty)) { _, _, _, _ ->
            entered.complete(Unit)
            awaitCancellation()
        }
        val fail = AgentTool(ToolDeclaration("fail", "", empty)) { _, _, _, _ -> error("failed") }
        val calls = runner(wait, fail, sequential = true)
        val active = async { calls.execute("root", "wait") }
        entered.await()
        active.cancelAndJoin()
        assertTrue(calls.execute("root", "fail").isError)
        val snapshot = assertNotNull(calls.takeRecord("root")?.calls)
        assertEquals(JsonPrimitive(false), snapshot["complete"])
        assertEquals(listOf("unfinished", "error"), snapshot.objects("calls").map { it.string("status") })
        assertEquals("failed", snapshot.objects("calls").last().string("error"))
    }

    @Test fun snapshotsFreezeArgumentsAndBoundUtf8BytesAndErrors() {
        val recorder = NestedCallRecorder()
        assertNull(recorder.snapshot())
        val args = mutableMapOf<String, JsonElement>("x" to JsonPrimitive(1))
        val small = recorder.start(ToolCall("a", "t", JsonObject(args)))
        args.clear()
        val before = assertNotNull(recorder.snapshot())
        recorder.finish(small, false, "")
        assertEquals(JsonPrimitive(false), before["complete"])
        val first = before.objects("calls").single()
        assertEquals("unfinished", first.string("status"))
        assertEquals(JsonPrimitive(1), first.getValue("arguments").jsonObject["x"])
        assertEquals(JsonPrimitive(true), recorder.snapshot()?.get("complete"))

        val large = buildJsonObject { put("text", "\u754c".repeat(3000)) }
        val big = recorder.start(ToolCall("b", "t", large))
        recorder.finish(big, true, "x".repeat(1000))
        val snapshot = assertNotNull(recorder.snapshot())
        assertEquals(JsonPrimitive(false), snapshot["complete"])
        val last = snapshot.objects("calls").last()
        assertFalse("arguments" in last)
        assertEquals(JsonPrimitive(9011), last["argumentsBytes"])
        assertEquals(NESTED_CALL_LIMITS.maxErrorChars, last.string("error")?.length)
    }

    @Test fun totalByteBudgetIncludesOnlyRetainedArguments() {
        val recorder = NestedCallRecorder()
        val chunk = buildJsonObject { put("text", "x".repeat(7000)) }
        repeat(6) { recorder.finish(recorder.start(ToolCall("c$it", "t", chunk)), false, "") }
        recorder.finish(recorder.start(ToolCall("small", "t", empty)), false, "")
        val snapshot = assertNotNull(recorder.snapshot())
        assertEquals(JsonPrimitive(false), snapshot["complete"])
        val retained = snapshot.objects("calls").filter { "arguments" in it }
        assertEquals(listOf("c0", "c1", "c2", "c3", "small"), retained.map { it.string("id") })
    }

    @Test fun droppedCallsStillExecuteAndContributeUsage() = runTest {
        val tool = AgentTool(ToolDeclaration("t", "", empty)) { _, _, _, _ ->
            ToolResult(buildJsonObject { put("usage", usage(1, true)) })
        }
        val calls = runner(tool)
        val count = NESTED_CALL_LIMITS.maxCalls + 1
        repeat(count) { calls.execute("root", "t") }
        val summary = assertNotNull(calls.takeRecord("root"))
        val snapshot = assertNotNull(summary.calls)
        assertEquals(NESTED_CALL_LIMITS.maxCalls, snapshot.objects("calls").size)
        assertEquals(JsonPrimitive(false), snapshot["complete"])
        assertEquals(JsonPrimitive(count), summary.usage?.get("totalTokens"))
    }

    @Test fun clearDropsUnclaimedRecords() = runTest {
        val echo = AgentTool(ToolDeclaration("echo", "", empty)) { _, _, _, _ -> ToolResult.text("ok") }
        val calls = runner(echo)
        calls.execute("root", "echo")
        calls.clear()
        assertNull(calls.takeRecord("root"))
    }
}
