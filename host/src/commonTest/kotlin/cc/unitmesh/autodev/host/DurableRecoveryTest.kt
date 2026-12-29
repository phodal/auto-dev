package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.ToolDeclaration
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.coding.BoundaryDecision
import cc.unitmesh.autodev.coding.BoundaryPhase
import cc.unitmesh.autodev.coding.SessionHooks
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.durable.MemoryDurableStore
import cc.unitmesh.autodev.durable.MemoKey
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNotEquals

class DurableRecoveryTest {
    private val model = Model("fixture", "local", "test")
    private val binding = ExecutionBinding("owner", "session", "laptop", "/workspace")
    private val allow = Authorizer { Permission.Allow }

    @Test fun durableModelTaskIdsAreUniqueAcrossRequests() {
        val ids = List(128) { durableModelTaskId() }
        assertEquals(128, ids.toSet().size)
        assertTrue(ids.all { it.startsWith("model-") })
        assertNotEquals(ids.first(), ids.last())
    }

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
        assertTrue(manager.getEntries().any { it.toString().contains("interrupted") })
        assertFalse(run.messages.any { it.text.contains("Cannot continue") })
        host.close()
        store.close()
    }

    @Test fun resumeDoesNotRepeatAProcessToolAfterAMidToolCrash() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        manager.appendMessage(Message.user("run").fields)
        val call = cc.unitmesh.autodev.ai.ToolCall("call-1", "run", buildJsonObject { put("target", "note") })
        manager.appendMessage(
            Message.assistant(model, listOf(call.fields), StopReason.TOOL_USE).fields
        )
        store.commit(lease) {
            putUnknownReceipt(
                cc.unitmesh.autodev.durable.DurableReceipt(
                    STABLE_OPERATION_ATTEMPT, "call-1", "sig", buildJsonObject { put("tool", "run") }
                )
            )
        }
        var processes = 0
        val tool = AgentTool(
            ToolDeclaration("run", "process", Json.parseToJsonElement(
                """{"type":"object","properties":{"target":{"type":"string"}},"required":["target"]}"""
            ) as kotlinx.serialization.json.JsonObject)
        ) { _, _, _, _ -> processes++; ToolResult.text("ran") }
        val host = ExecutionHost(
            binding, manager, model, ModelStream { _, _ -> Message.assistant(model, listOf(textBlock("recovered"))) },
            listOf(Registration(tool, Effect.PROCESS, "1")), allow,
            durable = DurableRuntime(store, lease),
        )
        val run = host.resume()
        assertEquals(0, processes)
        assertEquals("recovered", run.messages.last().text)
        assertTrue(manager.getEntries().any { it.toString().contains("interrupted") })
        host.close()
        store.close()
    }

    @Test fun resumeReplaysAReadToolAfterAMidToolCrash() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        manager.appendMessage(Message.user("read").fields)
        val call = cc.unitmesh.autodev.ai.ToolCall("call-1", "lookup", buildJsonObject { put("target", "note") })
        manager.appendMessage(
            Message.assistant(model, listOf(call.fields), StopReason.TOOL_USE).fields
        )
        var reads = 0
        val tool = AgentTool(
            ToolDeclaration("lookup", "read", Json.parseToJsonElement(
                """{"type":"object","properties":{"target":{"type":"string"}},"required":["target"]}"""
            ) as kotlinx.serialization.json.JsonObject)
        ) { _, _, _, _ -> reads++; ToolResult.text("found") }
        val host = ExecutionHost(
            binding, manager, model, ModelStream { _, _ -> Message.assistant(model, listOf(textBlock("recovered"))) },
            listOf(Registration(tool, Effect.READ, "1")), allow,
            durable = DurableRuntime(store, lease),
        )
        val run = host.resume()
        assertEquals(1, reads)
        assertEquals("recovered", run.messages.last().text)
        host.close()
        store.close()
    }

    @Test fun resumeContinuesATruncatedAssistantTurn() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        manager.appendMessage(Message.user("write").fields)
        manager.appendMessage(Message.assistant(model, listOf(textBlock("partial")), StopReason.LENGTH).fields)
        var calls = 0
        val host = ExecutionHost(
            binding, manager, model, ModelStream { _, _ ->
                calls++
                Message.assistant(model, listOf(textBlock("finished")))
            },
            emptyList(), allow, durable = DurableRuntime(store, lease),
        )
        val run = host.resume()
        assertEquals(1, calls)
        assertEquals("finished", run.messages.last().text)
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

    @Test fun pendingRequestIdThatNeverStartedIsSubmittedOnRetry() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        store.commit(lease) {
            recordSubmission(
                "req-busy",
                buildJsonObject {
                    put("requestId", "req-busy")
                    put("text", "second")
                    put("status", "pending")
                },
            )
        }
        var calls = 0
        val host = ExecutionHost(
            binding, manager, model, ModelStream { request, _ ->
                calls++
                Message.assistant(model, listOf(textBlock(request.messages.last().text)))
            },
            emptyList(), allow, durable = DurableRuntime(store, lease),
        )
        val run = host.prompt("second", "req-busy")
        assertEquals(1, calls)
        assertEquals("second", run.messages.last().text)
        assertEquals("completed", store.findSubmission(binding.sessionId, "req-busy")!!.string("status"))
        host.close()
        store.close()
    }

    @Test fun reusedCallIdDoesNotReplayADifferentToolReceipt() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        manager.appendMessage(Message.user("edit").fields)
        val call = cc.unitmesh.autodev.ai.ToolCall("call-1", "change", buildJsonObject { put("target", "fileB") })
        manager.appendMessage(Message.assistant(model, listOf(call.fields), StopReason.TOOL_USE).fields)
        store.commit(lease) {
            putUnknownReceipt(
                cc.unitmesh.autodev.durable.DurableReceipt(
                    STABLE_OPERATION_ATTEMPT, "call-1", "sig",
                    buildJsonObject {
                        put("tool", "change")
                        put("arguments", buildJsonObject { put("target", "fileA") })
                    },
                )
            )
            completeReceipt(
                STABLE_OPERATION_ATTEMPT, "call-1", "sig",
                buildJsonObject { put("content", "wrote-fileA") },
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
        assertTrue(manager.getEntries().any { it.toString().contains("does not match") })
        assertFalse(run.messages.any { it.text.contains("wrote-fileA") })
        host.close()
        store.close()
    }

    @Test fun recoveredReadDenialIsRecordedAsAnError() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        manager.appendMessage(Message.user("read").fields)
        val call = cc.unitmesh.autodev.ai.ToolCall("call-1", "lookup", buildJsonObject { put("target", "note") })
        manager.appendMessage(Message.assistant(model, listOf(call.fields), StopReason.TOOL_USE).fields)
        val tool = AgentTool(
            ToolDeclaration("lookup", "read", Json.parseToJsonElement(
                """{"type":"object","properties":{"target":{"type":"string"}},"required":["target"]}"""
            ) as kotlinx.serialization.json.JsonObject)
        ) { _, _, _, _ -> ToolResult.text("found") }
        val host = ExecutionHost(
            binding, manager, model, ModelStream { _, _ -> Message.assistant(model, listOf(textBlock("recovered"))) },
            listOf(Registration(tool, Effect.READ, "1")), Authorizer { Permission.Deny("no reads") },
            durable = DurableRuntime(store, lease),
        )
        host.resume()
        val result = manager.getEntries().last { it.toString().contains("toolResult") }
        assertTrue(result.toString().contains("\"isError\":true"))
        assertTrue(result.toString().contains("no reads"))
        host.close()
        store.close()
    }

    @Test fun hookMemoIsReusedAfterRestart() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        var hookCalls = 0
        val hooks = SessionHooks(handles = { it == BoundaryPhase.TURN_END }) { _, _ ->
            hookCalls++
            BoundaryDecision(continueRun = false)
        }
        val host = ExecutionHost(
            binding, manager, model, ModelStream { _, _ -> Message.assistant(model, listOf(textBlock("done"))) },
            emptyList(), allow, sessionHooks = hooks, durable = DurableRuntime(store, lease),
        )
        host.prompt("hello")
        assertEquals(1, hookCalls)
        val assistantId = manager.getEntries().last { entry ->
            entry["type"].toString().contains("message") && entry.toString().contains("assistant")
        }["id"].toString().trim('"')
        val memo = store.getMemo(binding.sessionId, MemoKey(assistantId, "turn_end"))
        assertTrue(memo != null)
        host.close()

        val restored = SessionManager.inMemory(binding.workspace, binding.sessionId, listOf(manager.header) + manager.getEntries())
        var restartedHookCalls = 0
        val restarted = ExecutionHost(
            binding, restored, model, ModelStream { request, _ ->
                if (request.messages.last().role == "toolResult") {
                    Message.assistant(model, listOf(textBlock("recovered")))
                } else {
                    Message.assistant(model, listOf(textBlock("again")))
                }
            },
            emptyList(), allow,
            sessionHooks = SessionHooks(handles = { it == BoundaryPhase.TURN_END }) { event, preview ->
                restartedHookCalls++
                if (event.messageEntryId == assistantId) error("restarted hook should reuse memo")
                BoundaryDecision(continueRun = false)
            },
            durable = DurableRuntime(store, lease),
        )
        restarted.prompt("hello again")
        assertEquals(1, restartedHookCalls)
        restarted.close()
        store.close()
    }

    @Test fun authorizationMemoIsReusedWhenAReadToolIsReplayed() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        manager.appendMessage(Message.user("read").fields)
        val call = cc.unitmesh.autodev.ai.ToolCall("call-1", "lookup", buildJsonObject { put("target", "note") })
        manager.appendMessage(
            Message.assistant(model, listOf(call.fields), StopReason.TOOL_USE).fields
        )
        store.commit(lease) {
            putMemo(
                MemoKey(
                    listOf(
                        "call-1", "lookup", "1", "READ",
                        binding.principal, binding.target, binding.workspace,
                        call.arguments.toString(),
                    ).joinToString("|"),
                    "authorize",
                ),
                buildJsonObject { put("allow", true) },
            )
        }
        var reads = 0
        var authorizations = 0
        val tool = AgentTool(
            ToolDeclaration("lookup", "read", Json.parseToJsonElement(
                """{"type":"object","properties":{"target":{"type":"string"}},"required":["target"]}"""
            ) as kotlinx.serialization.json.JsonObject)
        ) { _, _, _, _ -> reads++; ToolResult.text("found") }
        val host = ExecutionHost(
            binding, manager, model, ModelStream { _, _ -> Message.assistant(model, listOf(textBlock("recovered"))) },
            listOf(Registration(tool, Effect.READ, "1")),
            Authorizer { authorizations++; Permission.Deny("should reuse memo") },
            durable = DurableRuntime(store, lease),
        )
        val run = host.resume()
        assertEquals(1, reads)
        assertEquals(0, authorizations)
        assertEquals("recovered", run.messages.last().text)
        host.close()
        store.close()
    }

    @Test fun backgroundCompactionDoesNotBlockAnActivePrompt() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val host = ExecutionHost(
            binding, manager, model, ModelStream { _, _ ->
                entered.complete(Unit)
                release.await()
                Message.assistant(model, listOf(textBlock("done")))
            },
            emptyList(), allow, durable = DurableRuntime(store, lease),
        )
        val run = async { host.prompt("hello") }
        entered.await()
        assertEquals(null, host.compactInBackground())
        release.complete(Unit)
        assertEquals("done", run.await().messages.last().text)
        host.awaitBackgroundCompaction()
        host.close()
        store.close()
    }

    @Test fun closeWaitsForInFlightBackgroundCompaction() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        val host = ExecutionHost(
            binding, manager, model, ModelStream { _, _ -> Message.assistant(model, listOf(textBlock("done"))) },
            emptyList(), allow, durable = DurableRuntime(store, lease),
        )
        host.prompt("hello")
        host.compactInBackground()
        host.close()
        store.close()
    }

    @Test fun nextPromptWaitsForBackgroundCompactionOnlyWhenContextDoesNotFit() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        var compacting = kotlinx.coroutines.CompletableDeferred<Unit>()
        var releaseCompact = kotlinx.coroutines.CompletableDeferred<Unit>()
        var hang = false
        val host = ExecutionHost(
            binding, manager, model, ModelStream { _, _ -> Message.assistant(model, listOf(textBlock("done"))) },
            emptyList(), allow, durable = DurableRuntime(store, lease),
            compaction = cc.unitmesh.autodev.coding.CompactionPolicy(
                summarizer = { _, _ ->
                    if (hang) {
                        compacting.complete(Unit)
                        releaseCompact.await()
                    }
                    Message.assistant(model, listOf(textBlock("summary")))
                },
                settings = cc.unitmesh.autodev.coding.compaction.CompactionSettings(
                    enabled = true, reserveTokens = 0, keepRecentTokens = 1,
                ),
                contextWindow = 80,
            ),
        )
        try {
            host.prompt("hello")
            hang = true
            assertEquals(null, host.compactInBackground())
            compacting.await()
            val fitting = host.prompt("ok")
            assertEquals("done", fitting.messages.last().text)
            hang = false
            releaseCompact.complete(Unit)
            host.awaitBackgroundCompaction()
            // Compaction leaves the branch tip compacted. A later turn makes another summary legal.
            hang = false
            host.prompt("next")
            compacting = kotlinx.coroutines.CompletableDeferred()
            releaseCompact = kotlinx.coroutines.CompletableDeferred()
            hang = true
            assertEquals(null, host.compactInBackground())
            compacting.await()
            val next = async { host.prompt("again ".repeat(80)) }
            delay(50)
            assertFalse(next.isCompleted)
            releaseCompact.complete(Unit)
            host.awaitBackgroundCompaction()
            assertEquals("done", next.await().messages.last().text)
        } finally {
            hang = false
            releaseCompact.complete(Unit)
            host.close()
            store.close()
        }
    }

    @Test fun executionEnvRejectsAnOfflineTarget() = runTest {
        val failed = runCatching {
            MappedExecutionEnvFactory(emptyMap()).create(binding.copy(target = "remote-sandbox"))
        }
        assertTrue(failed.isFailure)
        assertTrue(failed.exceptionOrNull()?.message.orEmpty().contains("offline"))
    }
}

private fun DurableBinding(binding: ExecutionBinding) =
    cc.unitmesh.autodev.durable.DurableBinding(binding.principal, binding.sessionId, binding.target, binding.workspace)
