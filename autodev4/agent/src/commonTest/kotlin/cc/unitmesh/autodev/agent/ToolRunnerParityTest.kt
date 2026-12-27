package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class ToolRunnerParityTest {
    private val model = Model("test", "local", "fixture")
    private val declaration = ToolDeclaration("work", "work", buildJsonObject {})
    private val call = ToolCall("a", "work", buildJsonObject {})
    private fun use(vararg calls: ToolCall) = Message.assistant(model, calls.map { it.fields }, StopReason.TOOL_USE)
    private fun config(hooks: ToolHooks) = LoopConfig(model, ModelStream { _, _ -> error("Unexpected request") }, hooks = hooks)

    @Test fun preparationCanNormalizeNonObjectArgumentsBeforeValidation() = runTest {
        val schema = Json.parseToJsonElement(
            """{"type":"object","properties":{"value":{"type":"integer"}},"required":["value"]}"""
        ).jsonObject
        val tool = AgentTool(declaration.copy(parameters = schema), prepareArguments = { raw ->
            buildJsonObject { put("value", raw.jsonPrimitive.contentOrNull ?: "5") }
        }) { _, args, _, _ -> ToolResult.text(args.getValue("value").jsonPrimitive.int.toString()) }
        val plain = AgentTool(declaration) { _, _, _, _ -> error("Must not execute") }
        for ((value, reply) in listOf(JsonPrimitive("7") to "7", JsonNull to "5")) {
            val raw = ToolCall(JsonObject(call.fields + ("arguments" to value)))
            val outcome = runToolCall(raw, use(raw), AgentContext(tools = listOf(tool)))
            assertFalse(outcome.isError)
            assertEquals(reply, outcome.message().text)
            assertEquals(value, outcome.call.fields["arguments"])
            val rejected = runToolCall(raw, use(raw), AgentContext(tools = listOf(plain)))
            assertTrue(rejected.isError)
            assertNull(rejected.durationMs)
        }
    }

    @Test fun parallelPreflightFinishesRejectionsInlineAndStartsAllPeersBeforeFinalizing() = runTest {
        val trace = mutableListOf<String>()
        val tool = AgentTool(declaration) { id, _, _, _ ->
            trace.add("run $id")
            if (id == "c") delay(1)
            ToolResult.text(id)
        }
        val hooks = ToolHooks(
            before = {
                trace.add("before ${it.call.id}")
                if (it.call.id == "b") BeforeTool(block = true, terminate = true) else null
            },
            after = { input, _ ->
                trace.add("after ${input.call.id}")
                if (input.call.id == "a") input.signal.abort()
                buildJsonObject { put("terminate", true) }
            }
        )
        val assistant = use(call, ToolCall("b", "work", call.arguments), ToolCall("c", "work", call.arguments))
        val batch = executeBatch(AgentContext(tools = listOf(tool)), assistant, config(hooks), AbortSignal()) {
            if (it is AgentEvent.ToolEnd) trace.add("end ${it.outcome.call.id}")
            if (it is AgentEvent.MessageEnd) trace.add("record ${it.message.fields.string("toolCallId")}")
        }
        assertEquals(listOf(
            "before a", "before b", "end b", "before c", "run a", "run c",
            "after a", "end a", "after c", "end c", "record a", "record b", "record c"
        ), trace)
        assertTrue(batch.terminate)
        assertEquals(listOf("a", "Tool execution was blocked", "c"), batch.messages.map { it.text })
    }

    @Test fun oneSequentialToolMakesTheBatchSettleEachCallBeforeStartingTheNext() = runTest {
        val trace = mutableListOf<String>()
        val first = AgentTool(declaration) { _, _, signal, _ ->
            signal.abort()
            error("interrupted")
        }
        val last = AgentTool(declaration.copy(name = "serial"), ExecutionMode.SEQUENTIAL) { _, _, _, _ ->
            fail("Aborted tool ran")
        }
        val hooks = ToolHooks(
            before = { trace.add("before ${it.call.id}"); null },
            after = { _, outcome ->
                assertTrue(outcome.isError)
                assertNotNull(outcome.durationMs)
                buildJsonObject { put("terminate", true) }
            }
        )
        val assistant = use(call, ToolCall("b", "serial", call.arguments))
        val batch = executeBatch(AgentContext(tools = listOf(first, last)), assistant, config(hooks), AbortSignal()) {
            if (it is AgentEvent.ToolStart) trace.add("start ${it.call.id}")
            if (it is AgentEvent.MessageEnd) trace.add(it.message.text)
        }
        assertEquals(listOf("start a", "before a", "interrupted", "start b", "Operation aborted"), trace)
        assertFalse(batch.terminate)
        assertNull(batch.messages.last().fields["durationMs"])
    }

    @Test fun nestedCallsDrainAcceptedUpdatesOnSuccessAndFailureAndIgnoreLateUpdates() = runTest {
        for (fails in listOf(false, true)) {
            val trace = mutableListOf<String>()
            lateinit var late: ToolUpdate
            val tool = AgentTool(declaration) { _, _, _, update ->
                late = update
                update(ToolResult.text("partial"))
                trace.add("return")
                if (fails) error("failed")
                ToolResult.text("done")
            }
            val hooks = ToolHooks(after = { _, _ -> trace.add("after"); null })
            val outcome = runToolCall(call, use(call), AgentContext(), listOf(tool), hooks) {
                trace.add(contentText(it.content))
                delay(1)
                trace.add("delivered")
            }
            late(ToolResult.text("late"))
            assertEquals(listOf("partial", "return", "delivered", "after"), trace)
            assertEquals(fails, outcome.isError)
            assertEquals(if (fails) "failed" else "done", outcome.message().text)
            assertNotNull(outcome.durationMs)
        }
    }

    @Test fun inlineUpdateThrowsAreToolFailuresButRejectedDeliveriesEscapeFinalization() = runTest {
        val tool = AgentTool(declaration) { _, _, _, update ->
            update(ToolResult.text("partial"))
            ToolResult.text("done")
        }
        val context = AgentContext(tools = listOf(tool))
        var finalized = 0
        val hooks = ToolHooks(after = { _, _ -> finalized++; null })
        val outcome = runToolCall(call, use(call), context, hooks = hooks) { error("inline") }
        assertTrue(outcome.isError)
        assertEquals("inline", outcome.message().text)
        val failure = assertFailsWith<IllegalStateException> {
            runToolCall(call, use(call), context, hooks = hooks) { delay(1); error("delivery") }
        }
        assertEquals("delivery", failure.message)
        assertEquals(1, finalized)
    }

    @Test fun nestedCallsValidatePreparedArgumentsAndKeepTheOriginalCall() = runTest {
        val schema = Json.parseToJsonElement(
            """{"type":"object","properties":{"n":{"type":"integer"}},"required":["n"]}"""
        ).jsonObject
        val tool = AgentTool(declaration.copy(parameters = schema), prepareArguments = {
            buildJsonObject { put("n", "2") }
        }) { _, args, _, _ -> ToolResult.text(args.getValue("n").jsonPrimitive.content) }
        val context = AgentContext(messages = listOf(use(call)))
        var approvals = 0
        val hooks = ToolHooks(before = {
            approvals++
            assertEquals(JsonPrimitive(2), it.arguments["n"])
            BeforeTool(arguments = buildJsonObject { put("n", 3) })
        })
        val damaged = ToolCall(JsonObject(call.fields + ("argumentsError" to JsonPrimitive("broken"))))
        val rejected = runToolCall(damaged, use(damaged), context, listOf(tool), hooks)
        assertTrue(rejected.isError)
        assertNull(rejected.durationMs)
        assertEquals(0, approvals)
        val outcome = runToolCall(call, use(call), context, listOf(tool), hooks)
        assertEquals("3", outcome.message().text)
        assertEquals(1, approvals)
        assertTrue(outcome.call.arguments.isEmpty())
        assertEquals(listOf("assistant"), context.messages.map { it.role })
    }
}
