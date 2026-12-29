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
import kotlinx.coroutines.CompletableDeferred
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

    @Test fun completedRequestRetainsItsAttemptAndAnswerAfterNextTurn() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        var calls = 0
        val host = ExecutionHost(
            binding, manager, model, ModelStream { _, _ ->
                calls++
                Message.assistant(model, listOf(textBlock("answer-$calls")))
            },
            emptyList(), allow, durable = DurableRuntime(store, lease),
        )
        try {
            val first = host.prompt("first", "req-1")
            host.prompt("second", "req-2")
            val retry = host.prompt("first", "req-1")
            assertEquals(2, calls)
            assertEquals(first, retry)
        } finally {
            host.close()
            store.close()
        }
    }

    @Test fun aCancelledOwnerCannotBeRevivedByTheHostFinallyBlock() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        val runtime = DurableRuntime(store, lease)
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val host = ExecutionHost(binding, manager, model, ModelStream { _, _ ->
            entered.complete(Unit)
            release.await()
            Message.assistant(model, listOf(textBlock("late")))
        }, emptyList(), allow, durable = runtime)
        val running = async { runCatching { host.prompt("go", "cancelled") } }
        entered.await()
        val attempt = checkNotNull(host.attempts.value)
        runtime.runner.cancelTree(lease, attempt.id)
        val cancelled = store.lookupTask(binding.sessionId, attempt.id)!!
        assertEquals(cc.unitmesh.autodev.durable.TaskStatus.CANCELLED, cancelled.status)
        release.complete(Unit)
        val result = running.await()
        assertEquals(cancelled, store.lookupTask(binding.sessionId, attempt.id))
        result.getOrNull()?.let { assertTrue(it.aborted) }
        val retry = host.prompt("go", "cancelled")
        assertTrue(retry.aborted)
        assertEquals(attempt, retry.attempt)
        host.close()
        store.close()
    }

    @Test fun retryOfStoppedPromptRetainsItsAbortedResultAndUnsentInput() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        var calls = 0
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val host = ExecutionHost(binding, manager, model, ModelStream { _, _ ->
            calls++
            entered.complete(Unit)
            release.await()
            Message.assistant(model, listOf(textBlock("late")))
        }, emptyList(), allow, durable = DurableRuntime(store, lease))
        val running = async { host.prompt("go", "req-stop") }
        entered.await()
        val attempt = checkNotNull(host.attempts.value)
        assertTrue(host.followUp(attempt, "pending"))
        assertTrue(host.stop(attempt))
        release.complete(Unit)
        val result = running.await()
        assertTrue(result.aborted)
        assertEquals(result, host.prompt("go", "req-stop"))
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

    @Test fun unknownWriteCannotBeRetriedWithAFreshCallId() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        manager.appendMessage(Message.user("edit").fields)
        val arguments = buildJsonObject { put("target", "note") }
        val call = cc.unitmesh.autodev.ai.ToolCall("call-1", "change", arguments)
        manager.appendMessage(Message.assistant(model, listOf(call.fields), StopReason.TOOL_USE).fields)
        val recorded = buildJsonObject {
            put("tool", "change")
            put("arguments", arguments)
        }
        store.commit(lease) {
            putUnknownReceipt(
                cc.unitmesh.autodev.durable.DurableReceipt(STABLE_OPERATION_ATTEMPT, "call-1", "sig", recorded)
            )
        }
        var writes = 0
        val tool = AgentTool(
            ToolDeclaration("change", "write", Json.parseToJsonElement(
                """{"type":"object","properties":{"target":{"type":"string"}},"required":["target"]}"""
            ) as kotlinx.serialization.json.JsonObject)
        ) { _, _, _, _ -> writes++; ToolResult.text("wrote") }
        var turns = 0
        var duplicateRequested = false
        val host = ExecutionHost(
            binding, manager, model,
            ModelStream { request, _ ->
                when (turns++) {
                    // The model retries the interrupted write under a fresh call id.
                    0 -> {
                        duplicateRequested = request.messages.any {
                            it.role == "toolResult" && it.fields.string("toolCallId") == "call-1" && "unknown" in it.text
                        }
                        Message.assistant(
                            model,
                            listOf(cc.unitmesh.autodev.ai.ToolCall("call-2", "change", arguments).fields),
                            StopReason.TOOL_USE,
                        )
                    }
                    // The refusal ends the turn; no further tool request is scripted.
                    1 -> Message.assistant(model, listOf(textBlock("recovered")))
                    else -> error("More than 2 scripted model turns")
                }
            },
            listOf(Registration(tool, Effect.WRITE, "1")), allow,
            durable = DurableRuntime(store, lease),
        )
        val run = host.resume()
        assertEquals(0, writes)
        assertTrue(duplicateRequested)
        assertEquals(2, turns)
        assertEquals("recovered", run.messages.last().text)
        val receipts = store.listReceipts(binding.sessionId)
        val original = receipts.last { it.callId == "call-1" }
        assertEquals(
            cc.unitmesh.autodev.durable.DurableReceipt(STABLE_OPERATION_ATTEMPT, "call-1", "sig", recorded),
            original,
        )
        assertEquals(null, original.result)
        assertEquals(emptyList(), receipts.filter { it.callId == "call-2" })
        val refused = manager.getEntries().last { it.toString().contains("toolResult") }
        assertTrue(refused.toString().contains("call-2"))
        assertTrue(refused.toString().contains("\"isError\":true"))
        assertTrue(refused.toString().contains("unknown"))
        host.close()
        store.close()
    }

    @Test fun retryOfAnUnknownWriteOutcomeIsRefusedWithoutADurableEffect() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        var writes = 0
        val written = mutableListOf<kotlinx.serialization.json.JsonObject>()
        // Adds a default value to the final arguments, so the stored intent differs from the raw arguments.
        val tool = AgentTool(
            ToolDeclaration("change", "write", Json.parseToJsonElement(
                """{"type":"object","properties":{"target":{"type":"string"},"mode":{"type":"string"}},"required":["target"]}"""
            ) as kotlinx.serialization.json.JsonObject),
            prepareArguments = { raw ->
                val obj = raw as kotlinx.serialization.json.JsonObject
                buildJsonObject {
                    obj.forEach { (key, value) -> put(key, value) }
                    if ("mode" !in obj) put("mode", "default")
                }
            },
        ) { id, args, _, _ ->
            writes++
            written += args
            if (id == "call-1") error("Lost response after dispatch")
            ToolResult.text("wrote")
        }
        val registrations = listOf(Registration(tool, Effect.WRITE, "1"))

        // First host: the write is dispatched, then fails so its receipt stays Unknown.
        val firstManager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), firstManager.header)
        var firstTurns = 0
        val first = ExecutionHost(
            binding, firstManager, model,
            ModelStream { _, _ ->
                when (firstTurns++) {
                    0 -> Message.assistant(
                        model,
                        listOf(cc.unitmesh.autodev.ai.ToolCall("call-1", "change", buildJsonObject { put("target", "note") }).fields),
                        StopReason.TOOL_USE,
                    )
                    else -> Message.assistant(model, listOf(textBlock("failed")))
                }
            },
            registrations, allow, durable = DurableRuntime(store, lease),
        )
        try {
            first.prompt("edit")
            assertEquals(1, writes)
            written.clear()
            val unknown = store.listReceipts(binding.sessionId).single { it.callId == "call-1" }
            assertEquals(null, unknown.result)
            assertEquals("change", unknown.intent.string("tool"))
            assertEquals(canonicalJson(buildJsonObject { put("target", "note"); put("mode", "default") }), unknown.intent["arguments"])
        } finally {
            first.close()
        }

        // Second host: an equivalent retry with explicit defaults and a different argument.
        val secondManager = SessionManager.inMemory(
            binding.workspace, binding.sessionId, listOf(firstManager.header) + firstManager.getEntries()
        )
        store.bind(lease, DurableBinding(binding), secondManager.header)
        val retryArguments = buildJsonObject { put("target", "note"); put("mode", "default") }
        val otherArguments = buildJsonObject { put("target", "other"); put("mode", "default") }
        var secondTurns = 0
        val second = ExecutionHost(
            binding, secondManager, model,
            ModelStream { _, _ ->
                when (secondTurns++) {
                    0 -> Message.assistant(
                        model,
                        listOf(
                            cc.unitmesh.autodev.ai.ToolCall("call-2", "change", retryArguments).fields,
                            cc.unitmesh.autodev.ai.ToolCall("call-3", "change", otherArguments).fields,
                        ),
                        StopReason.TOOL_USE,
                    )
                    else -> Message.assistant(model, listOf(textBlock("recovered")))
                }
            },
            registrations, allow, durable = DurableRuntime(store, lease),
        )
        try {
            val run = second.prompt("edit again")
            // The unknown operation was never replayed, and only the different arguments ran.
            assertEquals(2, writes)
            assertEquals(listOf(otherArguments), written)
            assertEquals(emptyList(), store.listReceipts(binding.sessionId).filter { it.callId == "call-2" })
            assertTrue(store.listReceipts(binding.sessionId).single { it.callId == "call-3" }.result != null)
            val refused = secondManager.getEntries().last { it.toString().contains("toolResult") }
            assertTrue(refused.toString().contains("call-3"))
            val refusedRetry = secondManager.getEntries().first {
                it.toString().contains("toolResult") && it.toString().contains("call-2")
            }
            assertTrue(refusedRetry.toString().contains("\"isError\":true"))
            assertTrue(refusedRetry.toString().contains("unknown"))
            assertEquals("recovered", run.messages.last().text)
        } finally {
            second.close()
            store.close()
        }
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

    @Test fun concurrentPromptsWithDifferentRequestIdsOnTheSameHostOnlyAcceptOneSubmission() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val host = ExecutionHost(
            binding, manager, model, ModelStream { request, _ ->
                calls++
                entered.complete(Unit)
                // A real suspension keeps the first submission in flight while the second is offered.
                release.await()
                Message.assistant(model, listOf(textBlock(request.messages.last().text)))
            },
            emptyList(), allow, durable = DurableRuntime(store, lease),
        )
        try {
            val first = async { host.prompt("first", "req-a") }
            entered.await()
            val accepted = checkNotNull(store.readDocument(binding.sessionId, activeSubmission(binding.sessionId)))
            assertEquals("req-a", accepted.string("requestId"))

            // A retry while the original is live must never start a second model call.
            kotlin.test.assertFailsWith<SubmissionConflict> { host.prompt("first", "req-a") }
            val conflict = runCatching { host.prompt("second", "req-b") }.exceptionOrNull()
            assertTrue(conflict is SubmissionConflict, "Expected SubmissionConflict but was $conflict")
            assertEquals(1, calls)
            assertEquals(accepted, store.readDocument(binding.sessionId, activeSubmission(binding.sessionId)))
            assertEquals(null, store.findSubmission(binding.sessionId, "req-b"))

            release.complete(Unit)
            val result = first.await()
            assertEquals("first", result.messages.last().text)
            assertEquals(result, host.prompt("first", "req-a"))
            assertEquals(1, calls)
            assertEquals(
                "req-a",
                checkNotNull(store.findSubmission(binding.sessionId, "req-a")).string("requestId"),
            )
        } finally {
            release.complete(Unit)
            host.close()
            store.close()
        }
    }

    @Test fun staleSubmissionReadCannotReplaceAnAlreadyCommittedAnswer() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        val original = RunResult(Attempt(binding.sessionId, "winner"), listOf(Message.user("accepted")), false)
        val won = DurableSubmission("race", "first", null).record(original.attempt, "completed", original)
        var inserted = false
        val interleaved = object : cc.unitmesh.autodev.durable.DurableStore by store {
            override suspend fun findSubmission(sessionId: String, requestId: String): kotlinx.serialization.json.JsonObject? {
                val stale = store.findSubmission(sessionId, requestId)
                if (!inserted) {
                    inserted = true
                    store.commit(lease) { recordSubmission(requestId, won) }
                }
                return stale
            }
        }
        var calls = 0
        val host = ExecutionHost(binding, manager, model, ModelStream { _, _ ->
            calls++
            Message.assistant(model, listOf(textBlock("unexpected")))
        }, emptyList(), allow, durable = DurableRuntime(interleaved, lease))
        try {
            kotlin.test.assertFailsWith<SubmissionConflict> { host.prompt("first", "race") }
            assertEquals(original, host.prompt("first", "race"))
            assertEquals(0, calls)
            assertEquals(won, store.findSubmission(binding.sessionId, "race"))
            assertEquals(null, store.readDocument(binding.sessionId, activeSubmission(binding.sessionId)))
        } finally {
            host.close()
            store.close()
        }
    }

    @Test fun legacyPendingWithJournaledWorkCannotInventANewAttempt() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        manager.appendMessage(Message.user("accepted").fields)
        store.commit(lease) {
            recordSubmission("legacy", buildJsonObject {
                put("requestId", "legacy")
                put("text", "accepted")
                put("status", "pending")
            })
        }
        var calls = 0
        val host = ExecutionHost(binding, manager, model, ModelStream { _, _ ->
            calls++
            Message.assistant(model, listOf(textBlock("unexpected")))
        }, emptyList(), allow, durable = DurableRuntime(store, lease))
        try {
            kotlin.test.assertFailsWith<SubmissionConflict> { host.prompt("accepted", "legacy") }
            assertEquals(0, calls)
            assertEquals("pending", store.findSubmission(binding.sessionId, "legacy")?.string("status"))
        } finally {
            host.close()
            store.close()
        }
    }

    @Test fun legacyCompletedSubmissionWithoutResultFieldsIsRejectedOnRetry() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        // A submission recorded by an older host: completed, but without attemptId, messages or aborted.
        store.commit(lease) {
            recordSubmission(
                "req-legacy",
                buildJsonObject {
                    put("requestId", "req-legacy")
                    put("text", "legacy")
                    put("status", "completed")
                },
            )
        }
        var calls = 0
        val host = ExecutionHost(
            binding, manager, model, ModelStream { _, _ ->
                calls++
                Message.assistant(model, listOf(textBlock("should not run")))
            },
            emptyList(), allow, durable = DurableRuntime(store, lease),
        )
        try {
            val before = manager.getEntries().size
            val failure = runCatching { host.prompt("legacy", "req-legacy") }.exceptionOrNull()
            assertTrue(failure is SubmissionConflict, "Expected SubmissionConflict but was $failure")
            assertEquals(0, calls)
            assertEquals(before, manager.getEntries().size)
            assertTrue(store.unfinishedTasks(binding.sessionId).isEmpty())
            assertEquals(null, store.readDocument(binding.sessionId, activeSubmission(binding.sessionId)))
        } finally {
            host.close()
            store.close()
        }
    }

    @Test fun repeatedPromptAfterCancellationReturnsTheSameCancelledResultWithoutReRunningTheModel() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(binding.workspace, binding.sessionId)
        store.bind(lease, DurableBinding(binding), manager.header)
        var calls = 0
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val host = ExecutionHost(
            binding, manager, model, ModelStream { _, _ ->
                calls++
                entered.complete(Unit)
                release.await()
                Message.assistant(model, listOf(textBlock("late")))
            },
            emptyList(), allow, durable = DurableRuntime(store, lease),
        )
        try {
            val running = async { host.prompt("go", "req-cancel") }
            entered.await()
            val attempt = checkNotNull(host.attempts.value)
            assertTrue(host.stop(attempt))
            release.complete(Unit)
            val first = running.await()
            assertTrue(first.aborted)
            assertEquals(attempt, first.attempt)
            assertEquals("cancelled", store.findSubmission(binding.sessionId, "req-cancel")!!.string("status"))

            val retry = host.prompt("go", "req-cancel")
            assertEquals(first.attempt.id, retry.attempt.id)
            assertTrue(retry.aborted)
            assertEquals(first.messages, retry.messages)
            assertEquals(first, retry)
            assertEquals(1, calls)

            // A third replay must stay stable as well.
            val again = host.prompt("go", "req-cancel")
            assertEquals(first, again)
            assertEquals(1, calls)
        } finally {
            release.complete(Unit)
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
