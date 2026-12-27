package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.ToolDeclaration
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.durable.MemoryDurableStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DurableRecoveryTest {
    private val model = Model("fixture", "local", "test")
    private val binding = ExecutionBinding("owner", "session", "laptop", "/workspace")
    private val allow = Authorizer { Permission.Allow }

    @Test fun resumeRepairsAnAssistantTailAfterAMidToolCrash() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        manager.appendMessage(Message.user("edit").fields)
        val call = cc.unitmesh.autodev.ai.ToolCall("call-1", "change", buildJsonObject { put("target", "note") })
        manager.appendMessage(
            Message.assistant(model, listOf(call.fields), StopReason.TOOL_USE).fields
        )
        store.commit(lease) {
            putUnknownReceipt(
                cc.unitmesh.autodev.durable.DurableReceipt(
                    STABLE_OPERATION_ATTEMPT, "call-1", "sig", buildJsonObject { put("tool", "change") }
                )
            )
        }
        var writes = 0
        val tool = AgentTool(
            ToolDeclaration("change", "write", Json.parseToJsonElement(
                """{"type":"object","properties":{"target":{"type":"string"}},"required":["target"]}"""
            ) as kotlinx.serialization.json.JsonObject)
        ) { _, _, _, _ -> writes++; ToolResult.text("wrote") }
        val host = ExecutionHost(
            binding, manager, model, ModelStream { _, _ -> Message.assistant(model, listOf(textBlock("recovered"))) },
            listOf(Registration(tool, Effect.WRITE, "1")), allow,
            durable = DurableRuntime(store, lease),
        )
        val run = host.resume()
        assertEquals(0, writes)
        assertEquals("recovered", run.messages.last().text)
        assertTrue(manager.getEntries().any { it["type"].toString().contains("message") })
        assertFalse(run.messages.any { it.text.contains("Cannot continue") })
        host.close()
        store.close()
    }

    @Test fun requestIdReturnsTheOriginalSubmissionWithoutASecondRun() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        var calls = 0
        val host = ExecutionHost(
            binding, manager, model, ModelStream { _, _ ->
                calls++
                Message.assistant(model, listOf(textBlock("once")))
            },
            emptyList(), allow, durable = DurableRuntime(store, lease),
        )
        assertEquals("once", host.prompt("hello", "req-1").messages.last().text)
        assertEquals(1, calls)
        host.prompt("hello", "req-1")
        assertEquals(1, calls)
        host.close()
        store.close()
    }

    @Test fun executionEnvRejectsAnOfflineTarget() = runTest {
        val failed = runCatching {
            LocalJvmExecutionEnvFactory.create(binding.copy(target = "remote-sandbox"))
        }
        assertTrue(failed.isFailure)
        assertEquals("local-jvm", LocalJvmExecutionEnvFactory.create(binding.copy(target = "local-jvm")).target)
    }
}

private fun DurableBinding(binding: ExecutionBinding) =
    cc.unitmesh.autodev.durable.DurableBinding(binding.principal, binding.sessionId, binding.target, binding.workspace)
