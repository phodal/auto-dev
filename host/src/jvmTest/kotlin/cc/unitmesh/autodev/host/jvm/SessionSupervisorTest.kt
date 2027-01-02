package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.durable.*
import cc.unitmesh.autodev.durable.workflow.Decision
import cc.unitmesh.autodev.durable.workflow.Delivery
import cc.unitmesh.autodev.host.*
import cc.unitmesh.autodev.host.jvm.supervisor.*
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class SessionSupervisorTest {
    private val model = Model("fixture", "local", "test")
    private val spec = SessionSpec("session", "alice", "worker", "/work", "rev1", "local", "policy")
    private val allow = Authorizer { Permission.Allow }
    private val reply = Message.assistant(model, listOf(textBlock("answer")))

    @Test fun serviceShutdownReleasesTheLeaseAndRetainsTheOriginalSubmission() = runBlocking {
        MemoryDurableStore().use { store ->
            val entered = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Unit>()
            val first = SessionSupervisor(store, HostFactory {
                HostCapabilities(model, ModelStream { _, _ -> entered.complete(Unit); awaitCancellation() },
                    emptyList(), allow, release = { closed.complete(Unit) })
            })
            first.provision(spec)
            first.submit("session", "alice", "request", "hello")
            val running = launch { first.run(pollMillis = 5) { _, error -> throw error } }
            try { withTimeout(5_000) { entered.await() } } finally { running.cancelAndJoin() }
            assertTrue(closed.isCompleted)
            val prior = checkNotNull(store.findSubmission("session", "request"))
            assertEquals("pending", prior.string("status"))
            assertEquals(1, store.dueSessions(32).size)
            val second = SessionSupervisor(store, HostFactory {
                HostCapabilities(model, ModelStream { _, _ -> reply }, emptyList(), allow)
            })
            assertEquals(1, second.drainOnce())
            val done = checkNotNull(second.status("session", "alice", "request"))
            assertEquals("COMPLETED", done.status)
            assertEquals(prior.string("attemptId"), done.attemptId)
            assertEquals(1, store.readEntries("session").count { (it.entry["message"] as? JsonObject)?.string("role") == "user" })
            assertTrue(store.unfinishedTasks("session").isEmpty())
        }
    }

    @Test fun sqliteShutdownDuringReadAndItsReplayKeepsTheChildClaimable() = runBlocking {
        val home = Files.createTempDirectory("read-handoff-")
        try {
            val file = home.resolve("state.sqlite")
            val reads = AtomicInteger()
            val permissions = AtomicInteger()
            val models = AtomicInteger()
            var original: String? = null
            repeat(3) { generation ->
                SqliteDurableStore.open(file).use { store ->
                    val entered = CompletableDeferred<Unit>()
                    val read = AgentTool(ToolDeclaration("read", "read", buildJsonObject { put("type", "object") })) {
                        _, _, _, _ ->
                        reads.incrementAndGet()
                        entered.complete(Unit)
                        if (generation < 2) awaitCancellation()
                        ToolResult.text("recovered value")
                    }
                    val service = SessionSupervisor(store, HostFactory {
                        HostCapabilities(model, ModelStream { request, _ ->
                            if (models.getAndIncrement() == 0) Message.assistant(model,
                                listOf(ToolCall("read-1", "read", buildJsonObject {}).fields), StopReason.TOOL_USE)
                            else {
                                val result = request.messages.last { it.role == "toolResult" }
                                assertEquals("recovered value", result.text)
                                assertEquals(JsonPrimitive(false), result.fields["isError"])
                                reply
                            }
                        }, listOf(Registration(read, Effect.READ, "1")), Authorizer {
                            permissions.incrementAndGet()
                            Permission.Allow
                        })
                    })
                    if (generation == 0) {
                        service.provision(spec)
                        service.submit("session", "alice", "r", "read a file")
                    }
                    if (generation < 2) {
                        val job = launch { service.drainOnce() }
                        try { withTimeout(5_000) { entered.await() } } finally { job.cancelAndJoin() }
                        val pending = checkNotNull(store.findSubmission("session", "r"))
                        assertEquals("pending", pending.string("status"))
                        if (generation == 0) original = pending.string("attemptId")
                        assertEquals(original, pending.string("attemptId"))
                        assertEquals(TaskStatus.RUNNING, store.lookupTask("session", "read-1")?.status)
                        assertTrue(store.readEntries("session").none {
                            (it.entry["message"] as? JsonObject)?.string("role") == "toolResult"
                        })
                    } else {
                        assertEquals(1, service.drainOnce())
                        val done = checkNotNull(service.status("session", "alice", "r"))
                        assertEquals("COMPLETED", done.status)
                        assertEquals(original, done.attemptId)
                        assertEquals(TaskStatus.COMPLETED, store.lookupTask("session", "read-1")?.status)
                        assertTrue(store.unfinishedTasks("session").isEmpty())
                        assertEquals(3, permissions.get())
                        assertEquals(3, reads.get())
                        assertEquals(2, models.get())
                    }
                }
            }
        } finally { home.toFile().deleteRecursively() }
    }

    @Test fun supervisedEffectsInOneBatchWaitForThePreviousReceipt() = runBlocking {
        MemoryDurableStore().use { store ->
            val writes = java.util.concurrent.CopyOnWriteArrayList<String>()
            val empty = buildJsonObject {}
            val change = AgentTool(ToolDeclaration("change", "write", buildJsonObject { put("type", "object") })) {
                id, _, _, _ ->
                writes.add("start-$id")
                delay(50)
                writes.add("end-$id")
                ToolResult.text("saved")
            }
            var models = 0
            val service = SessionSupervisor(store, HostFactory {
                HostCapabilities(model, ModelStream { _, _ ->
                    if (models++ == 0) Message.assistant(model,
                        listOf("one", "two").map { ToolCall(it, "change", empty).fields }, StopReason.TOOL_USE)
                    else reply
                }, listOf(Registration(change, Effect.WRITE, "1")), allow)
            })
            service.provision(spec)
            service.submit("session", "alice", "batch", "update both")
            assertEquals(1, service.drainOnce())
            assertEquals(listOf("start-one", "end-one", "start-two", "end-two"), writes.toList())
            assertEquals(2, store.listReceipts("session").count { it.result != null })
            assertEquals("COMPLETED", service.status("session", "alice", "batch")?.status)
        }
    }

    @Test fun redeliveryCannotAcknowledgeAnAnswerFromADifferentBranch() = runBlocking {
        MemoryDurableStore().use { store ->
            var calls = 0
            val service = SessionSupervisor(store, HostFactory {
                HostCapabilities(model, ModelStream { _, _ -> calls++; reply }, emptyList(), allow,
                    release = { error("Simulate lost response after host commit") })
            })
            service.provision(spec.copy(maxAttempts = 1))
            service.submit("session", "alice", "first", "question")
            service.submit("session", "alice", "second", "next")
            assertFailsWith<IllegalStateException> { service.drainOnce() }
            assertEquals("completed", store.findSubmission("session", "first")?.string("status"))
            DurableSession.open(store, spec.binding, false, "writer").use { opened ->
                opened.manager.resetLeaf()
                opened.manager.appendMessage(Message.user("question").fields)
                // Even identical contents on a sibling branch do not identify the original answer.
                opened.manager.appendMessage(reply.fields)
            }
            assertEquals(1, service.drainOnce())
            val failed = checkNotNull(service.status("session", "alice", "first"))
            assertEquals("FAILED", failed.status)
            assertNull(failed.answer)
            assertEquals("QUEUED", service.status("session", "alice", "second")?.status)
            assertEquals(0, service.drainOnce())
            assertEquals(1, calls)
        }
    }

    @Test fun unknownWriteBlocksSubsequentCommandsAndLegacyResume() = runBlocking {
        MemoryDurableStore().use { store ->
            val modelCalls = AtomicInteger()
            val writes = AtomicInteger()
            val arguments = buildJsonObject { put("path", "a") }
            val change = AgentTool(ToolDeclaration("change", "write", Json.parseToJsonElement(
                """{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}"""
            ).jsonObject)) { _, _, _, _ ->
                writes.incrementAndGet()
                throw java.io.IOException("lost response")
            }
            val service = SessionSupervisor(store, HostFactory {
                HostCapabilities(model, ModelStream { _, _ ->
                    if (modelCalls.incrementAndGet() == 1) Message.assistant(model,
                        listOf("write-1", "write-2").map { ToolCall(it, "change", arguments).fields }, StopReason.TOOL_USE)
                    else reply
                }, listOf(Registration(change, Effect.WRITE, "1")), allow)
            })
            service.provision(spec)
            service.submit("session", "alice", "first", "change")
            service.submit("session", "alice", "second", "follow-up")
            assertEquals(1, service.drainOnce())
            assertEquals("UNKNOWN", service.status("session", "alice", "first")?.status)
            assertEquals("QUEUED", service.status("session", "alice", "second")?.status)
            assertEquals(0, service.drainOnce())
            assertNull(store.listReceipts("session").single().result)
            val before = store.cursor("session")
            DurableSession.open(store, spec.binding, false, "legacy").use { session ->
                val host = ExecutionHost(spec.binding, session.manager, model, ModelStream { _, _ ->
                    modelCalls.incrementAndGet()
                    reply
                }, emptyList(), allow, durable = DurableRuntime(store, session.lease))
                try {
                    assertFailsWith<SubmissionConflict> { host.resume() }
                    assertFailsWith<SubmissionConflict> { host.prompt("bypass", "new") }
                    assertFailsWith<SubmissionConflict> { host.compactInBackground() }
                } finally { host.close() }
            }
            assertEquals(before, store.cursor("session"))
            assertEquals(1, writes.get())
            assertEquals(1, modelCalls.get())
        }
    }

    @Test fun newArrivalsCannotStarveAnOlderSessionWhoseHeadJustAdvanced() = runBlocking {
        MemoryDurableStore().use { db ->
            val next = CompletableDeferred<Unit>()
            val pages = AtomicInteger()
            val store = object : SessionInboxStore by db {
                override suspend fun dueSessions(limit: Int, afterPosition: Long): List<InboxEntry> {
                    val page = pages.incrementAndGet()
                    if (page > 1) {
                        // Make the second request eligible behind the cursor, and always offer a newer head.
                        while (db.inboxEntry("session", "a1")?.finished != true) delay(5)
                        db.enqueue(spec.copy(sessionId = "new-$page").binding.durable(), "new",
                            buildJsonObject { put("text", "new") })
                    }
                    return db.dueSessions(limit, afterPosition)
                }
            }
            val service = SessionSupervisor(store, HostFactory {
                HostCapabilities(model, ModelStream { request, _ ->
                    if (request.messages.last().text == "second") next.complete(Unit)
                    reply
                }, emptyList(), allow)
            })
            service.provision(spec)
            service.provision(spec.copy(sessionId = "other"))
            for (i in 2..12) service.provision(spec.copy(sessionId = "new-$i"))
            service.submit("session", "alice", "a1", "first")
            service.submit("session", "alice", "a2", "second")
            service.submit("other", "alice", "b1", "other")
            val job = launch { service.run(2, 10) { _, error -> throw error } }
            try {
                withTimeout(5_000) {
                    while (!next.isCompleted && pages.get() < 8) delay(5)
                    assertTrue(next.isCompleted, "New arrivals kept the scan from returning to the old head")
                }
            } finally { job.cancelAndJoin() }
        }
    }

    @Test fun fullSchedulerKeepsItsPositionWhenTheOldestSessionCannotBeOpened() = runBlocking {
        MemoryDurableStore().use { db ->
            val failures = AtomicInteger()
            val good = CompletableDeferred<Unit>()
            var broken = false
            val store = object : SessionInboxStore by db {
                override suspend fun readDocument(sessionId: String, ref: DocumentRef): JsonObject? {
                    if (broken && sessionId == spec.sessionId && ref == managedSpec(sessionId)) {
                        // Keep the only slot busy across multiple polls. The broken row remains due.
                        delay(60)
                        error("Configuration unavailable")
                    }
                    return db.readDocument(sessionId, ref)
                }
            }
            val service = SessionSupervisor(store, HostFactory {
                HostCapabilities(model, ModelStream { _, _ -> good.complete(Unit); reply }, emptyList(), allow)
            })
            for (id in listOf(spec.sessionId, "good")) {
                service.provision(spec.copy(sessionId = id))
                service.submit(id, "alice", "r", "hello")
            }
            broken = true
            val job = launch { service.run(1, 5) { _, _ -> failures.incrementAndGet() } }
            try {
                withTimeout(5_000) {
                    while (!good.isCompleted && failures.get() < 3) delay(10)
                    assertTrue(good.isCompleted, "A broken first page starved the second page")
                    while (service.status("good", "alice", "r")?.status != "COMPLETED") delay(5)
                }
            } finally { job.cancelAndJoin() }
            assertTrue(failures.get() >= 1)
            assertTrue(db.readEntries(spec.sessionId).isEmpty())
        }
    }

    @Test fun startupFindsWorkDespiteBrokenFactoryAndLimitsRetries() = runBlocking {
        MemoryDurableStore().use { store ->
            val failures = AtomicInteger()
            val attempts = AtomicInteger()
            val good = CompletableDeferred<Unit>()
            val service = SessionSupervisor(store, HostFactory { current ->
                if (current.sessionId == "session") {
                    attempts.incrementAndGet()
                    error("Unavailable configuration")
                }
                HostCapabilities(model, ModelStream { _, _ -> good.complete(Unit); reply }, emptyList(), allow)
            })
            service.provision(spec.copy(maxAttempts = 2))
            service.provision(spec.copy(sessionId = "good"))
            service.submit("session", "alice", "bad", "bad")
            service.submit("good", "alice", "ok", "ok")
            val jobs = List(2) { launch { service.run(1, 5) { _, _ -> failures.incrementAndGet() } } }
            try {
                withTimeout(8_000) {
                    good.await()
                    while (service.status("session", "alice", "bad")?.status != "FAILED" ||
                        service.status("good", "alice", "ok")?.status != "COMPLETED") delay(10)
                }
            } finally { jobs.forEach { it.cancelAndJoin() } }
            assertEquals(2, attempts.get())
            assertEquals(2, failures.get())
            assertEquals(0, service.drainOnce())
            assertTrue(store.readEntries("session").isEmpty())
        }
    }

    @Test fun schedulerExpiresApprovalWithoutOpeningTheModelAndRejectsChangedConfiguration() = runBlocking {
        var now = 100L
        MemoryDurableStore { now }.use { store ->
            val gated = spec.copy(approvalTimeoutMillis = 40)
            fun reopen() = SessionSupervisor(store, HostFactory { error("No model before approval") })
            val service = reopen()
            service.provision(gated)
            service.provision(gated)
            assertFailsWith<IllegalArgumentException> { service.provision(gated.copy(workspaceVersion = "rev2")) }
            service.submit("session", "alice", "first", "hello")
            service.drainOnce()
            assertEquals(140L, reopen().status("session", "alice", "first")?.untilMillis)
            now = 139L
            assertEquals(0, reopen().drainOnce())
            now++
            assertEquals(1, reopen().drainOnce())
            assertEquals("TIMED_OUT", service.status("session", "alice", "first")?.status)
            assertEquals(Delivery.CLOSED, service.decide("session", "alice", "first", Decision("late", true)))
            assertEquals(0, reopen().drainOnce())
        }
    }

    @Test fun onlyMatchingConfirmedEffectsMayAdvanceAnInterruptedTurn() = runBlocking {
        for (window in listOf("missing", "reserved", "confirmed", "changed-version", "changed-arguments", "read")) {
            MemoryDurableStore().use { store ->
                val args = buildJsonObject { put("path", "a") }
                var calls = 0
                var effects = 0
                val tool = AgentTool(ToolDeclaration("example", "fixture", buildJsonObject { put("type", "object") })) {
                    _, _, _, _ -> effects++; ToolResult.text("unexpected replay")
                }
                val effect = if (window == "read") Effect.READ else Effect.WRITE
                val service = SessionSupervisor(store, HostFactory {
                    val version = if (window == "changed-version") "2" else "1"
                    HostCapabilities(model, ModelStream { request, _ ->
                        calls++
                        val result = request.messages.last { it.role == "toolResult" }
                        assertEquals("toolResult", result.role)
                        assertEquals("saved", result.text)
                        assertNotEquals(JsonPrimitive(true), result.fields["isError"])
                        reply
                    }, listOf(Registration(tool, effect, version)), allow)
                })
                service.provision(spec)
                service.submit("session", "alice", "first", "update")
                val original = Attempt("session", "original")
                val input = DurableSubmission("first", "update", null).record(original, "pending")
                DurableSession.open(store, spec.binding, false, "writer").use { session ->
                    session.manager.appendMessage(Message.user("update").fields)
                    session.manager.appendMessage(Message.assistant(model,
                        listOf(ToolCall("op", "example", args).fields), StopReason.TOOL_USE).fields)
                    store.commit(session.lease) {
                        recordSubmission("first", input)
                        putDocument(activeSubmission("session"), input)
                        putTask(TaskRecord(original.id, "session", TaskKind.EXTENSION,
                            replay = ReplayPolicy.SAFE, checkpoint = buildJsonObject {}, status = TaskStatus.RUNNING))
                        putTask(TaskRecord("op", "session", TaskKind.TOOL_CALL, original.id,
                            replay = replayPolicyFor(effect.name), checkpoint = args,
                            status = if (effect == Effect.READ) TaskStatus.COMPLETED else TaskStatus.RUNNING))
                        if (effect == Effect.READ) {
                            putDocument(DocumentRef("tool-result", "session", "op"), ToolResult.text("saved").fields)
                        }
                    }
                    if (window != "missing" && effect != Effect.READ) {
                        val recorded = if (window == "changed-arguments") buildJsonObject { put("path", "b") } else args
                        val op = Operation(spec.binding, OperationKey("session", STABLE_OPERATION_ATTEMPT, "op"),
                            "example", "1", effect, recorded)
                        session.receipts.claim(op)
                        if (window != "reserved") session.receipts.complete(op, ToolResult.text("saved"))
                    }
                }
                val done = window == "confirmed" || window == "read"
                assertEquals(1, service.drainOnce())
                val result = checkNotNull(service.status("session", "alice", "first"))
                assertEquals(if (done) "COMPLETED" else "UNKNOWN", result.status, window)
                assertEquals(original.id, result.attemptId)
                assertEquals(0, effects)
                assertEquals(if (done) 1 else 0, calls)
                assertEquals(0, service.drainOnce())
                if (!done) assertEquals(input, store.findSubmission("session", "first"))
            }
        }
    }

    @Test fun cancelWithUnconfirmedWriteRecordsUnknown() = runBlocking {
        MemoryDurableStore().use { store ->
            val entered = CompletableDeferred<Unit>()
            val arguments = buildJsonObject { put("path", "a") }
            val change = AgentTool(ToolDeclaration("change", "write", Json.parseToJsonElement(
                """{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}"""
            ).jsonObject)) { _, _, _, _ ->
                entered.complete(Unit)
                awaitCancellation()
            }
            val service = SessionSupervisor(store, HostFactory {
                HostCapabilities(model, ModelStream { _, _ ->
                    Message.assistant(model, listOf(ToolCall("write-1", "change", arguments).fields), StopReason.TOOL_USE)
                }, listOf(Registration(change, Effect.WRITE, "1")), allow)
            })
            service.provision(spec)
            service.submit("session", "alice", "first", "change")
            val running = launch { service.drainOnce() }
            try {
                withTimeout(5_000) { entered.await() }
            } finally {
                running.cancelAndJoin()
            }
            assertTrue(store.listReceipts("session").any { it.result == null })
            assertEquals("UNKNOWN", service.cancel("session", "alice", "first")?.status)
            assertEquals("UNKNOWN", service.status("session", "alice", "first")?.status)
        }
    }

    @Test fun cancelKeepsATerminalStateAndDoesNotResurrectOnDrain() = runBlocking {
        MemoryDurableStore().use { store ->
            val calls = AtomicInteger()
            val service = SessionSupervisor(store, HostFactory {
                HostCapabilities(model, ModelStream { _, _ -> calls.incrementAndGet(); reply }, emptyList(), allow)
            })
            service.provision(spec)
            service.submit("session", "alice", "cancel-me", "hello")
            assertEquals("CANCELLED", service.cancel("session", "alice", "cancel-me")?.status)
            assertEquals(0, service.drainOnce())
            assertEquals("CANCELLED", service.status("session", "alice", "cancel-me")?.status)
            assertEquals(0, calls.get())
        }
    }

    @Test fun auditedReceiptDoesNotHideALaterCrashBeforeReceipt() = runBlocking {
        MemoryDurableStore().use { store ->
            val writes = AtomicInteger()
            val arguments = buildJsonObject { put("path", "a") }
            val entered = CompletableDeferred<Unit>()
            val change = AgentTool(ToolDeclaration("change", "write", Json.parseToJsonElement(
                """{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}"""
            ).jsonObject)) { _, _, _, _ ->
                if (writes.incrementAndGet() == 1) throw java.io.IOException("lost response")
                entered.complete(Unit)
                awaitCancellation()
            }
            val service = SessionSupervisor(store, HostFactory {
                HostCapabilities(model, ModelStream { request, _ ->
                    val lastUser = request.messages.indexOfLast { it.role == "user" }
                    val answered = lastUser >= 0 && request.messages.drop(lastUser + 1).any { it.role == "toolResult" }
                    if (!answered) Message.assistant(model, listOf(ToolCall("w${writes.get() + 1}", "change", arguments).fields), StopReason.TOOL_USE)
                    else reply
                }, listOf(Registration(change, Effect.WRITE, "1")), allow)
            })
            service.provision(spec)
            service.submit("session", "alice", "first", "change")
            assertEquals(1, service.drainOnce())
            assertEquals("UNKNOWN", service.status("session", "alice", "first")?.status)
            service.reconcile("session", "alice", "first", "failed", "checked")
            service.submit("session", "alice", "second", "change again")
            val running = launch { service.drainOnce() }
            withTimeout(5_000) { entered.await() }
            running.cancelAndJoin()
            service.drainOnce()
            assertEquals("UNKNOWN", service.status("session", "alice", "second")?.status)
        }
    }
}
