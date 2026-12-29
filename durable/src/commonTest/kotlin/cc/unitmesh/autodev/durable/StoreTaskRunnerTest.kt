package cc.unitmesh.autodev.durable

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StoreTaskRunnerTest {
    private val empty = JsonObject(emptyMap())
    private val binding = DurableBinding("owner", "session", "local", "/workspace")

    private suspend fun open(store: DurableStore): SessionLease {
        val lease = store.acquire("session", "writer")
        store.bind(lease, binding, buildJsonObject { put("type", "session"); put("id", "session") })
        return lease
    }

    private fun record(
        id: String, status: TaskStatus = TaskStatus.REQUESTED, replay: ReplayPolicy = ReplayPolicy.SAFE,
        owner: String? = null, background: Boolean = false,
    ) = TaskRecord(id, "session", TaskKind.EXTENSION, owner, background, replay, empty, status)

    @Test fun recoveryLeavesUnstartedUnsafeTasksPending() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            store.commit(lease) {
                putTask(record("pending", replay = ReplayPolicy.AT_MOST_ONCE))
                putTask(record("running", TaskStatus.RUNNING, ReplayPolicy.AT_MOST_ONCE))
                putTask(record("safe", TaskStatus.RUNNING))
            }
            val before = store.cursor("session")!!.seq
            StoreTaskRunner(store).resumeUnfinished(lease)
            assertEquals(TaskStatus.REQUESTED, store.lookupTask("session", "pending")!!.status)
            assertEquals(TaskStatus.INTERRUPTED, store.lookupTask("session", "running")!!.status)
            assertEquals(TaskStatus.REQUESTED, store.lookupTask("session", "safe")!!.status)
            assertEquals(before + 1, store.cursor("session")!!.seq)
            val recovered = store.cursor("session")!!.seq
            StoreTaskRunner(store).resumeUnfinished(lease)
            assertEquals(recovered, store.cursor("session")!!.seq)
        }
    }

    @Test fun abandoningUnsafeParentCancelsOrdinaryDescendantsAndPreservesBackgroundBranch() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            store.commit(lease) {
                putTask(record("parent", TaskStatus.RUNNING, ReplayPolicy.AT_MOST_ONCE))
                putTask(record("child", TaskStatus.RUNNING, owner = "parent"))
                putTask(record("grandchild", owner = "child"))
                putTask(record("background", TaskStatus.RUNNING, owner = "parent", background = true))
                putTask(record("background-child", TaskStatus.RUNNING, owner = "background"))
            }
            StoreTaskRunner(store).resumeUnfinished(lease)
            assertEquals(TaskStatus.INTERRUPTED, store.lookupTask("session", "parent")!!.status)
            for (id in listOf("child", "grandchild")) assertEquals(TaskStatus.CANCELLED, store.lookupTask("session", id)!!.status)
            assertEquals(setOf("background", "background-child"), store.unfinishedTasks("session").map { it.id }.toSet())
        }
    }

    @Test fun cancellationIsAtomicAndTraversesAnAlreadyTerminalRoot() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            store.commit(lease) {
                putTask(record("parent", TaskStatus.COMPLETED))
                putTask(record("child", owner = "parent"))
                putTask(record("background", owner = "child", background = true))
                putTask(record("background-child", owner = "background"))
            }
            val runner = StoreTaskRunner(store)
            val before = store.cursor("session")!!.seq
            runner.cancelTree(lease, "parent")
            assertEquals(before + 1, store.cursor("session")!!.seq)
            assertEquals(TaskStatus.CANCELLED, store.lookupTask("session", "child")!!.status)
            assertEquals(setOf("background", "background-child"), store.unfinishedTasks("session").map { it.id }.toSet())
            runner.cancelTree(lease, "parent", includeBackground = true)
            assertEquals(emptyList(), store.unfinishedTasks("session"))
        }
    }

    @Test fun onlyOneConcurrentClaimReservesThePhase() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            store.commit(lease) { putTask(record("task")) }
            val runner = StoreTaskRunner(store)
            val claims = List(30) { async { runner.claim(lease, "task") } }.awaitAll()
            assertEquals(1, claims.count { it != null })
            assertEquals(TaskStatus.RUNNING, store.lookupTask("session", "task")!!.status)
        }
    }

    @Test fun aParkedUnsafeTaskSurvivesRecoveryAndWakesAtItsDeadline() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            var now = 10L
            val runner = StoreTaskRunner(store) { now }
            store.commit(lease) { putTask(record("sleep", replay = ReplayPolicy.AT_MOST_ONCE)) }
            runner.claim(lease, "sleep")
            val checkpoint = buildJsonObject { put("phase", "answer") }
            runner.park(lease, "sleep", checkpoint, TaskWait.Sleep(untilMillis = 100))
            runner.resumeUnfinished(lease)
            assertEquals(TaskStatus.SLEEPING, store.lookupTask("session", "sleep")!!.status)
            now = 100
            assertEquals(listOf("sleep"), runner.wakeDue(lease))
            assertEquals(checkpoint, runner.claim(lease, "sleep")!!.checkpoint)
            assertEquals(emptyList(), runner.wakeDue(lease))
        }
    }

    @Test fun signalBeforeParkIsDurableAndDoesNotReplaceTheFirstPayload() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            val runner = StoreTaskRunner(store)
            store.commit(lease) { putTask(record("task")) }
            val value = buildJsonObject { put("answer", 42) }
            assertTrue(runner.signal(lease, "task", "approval-1", value))
            assertFalse(runner.signal(lease, "task", "approval-1", empty))
            runner.claim(lease, "task")
            runner.park(lease, "task", empty, TaskWait.Sleep(signal = "approval-1"))
            assertEquals(TaskStatus.REQUESTED, store.lookupTask("session", "task")!!.status)
            assertEquals(value, runner.signalValue("session", "task", "approval-1"))
            assertFalse(runner.signal(lease, "missing", "key", empty))
        }
    }

    @Test fun aSignalWakesOnlyTheMatchingTaskAndKey() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            val runner = StoreTaskRunner(store)
            store.commit(lease) { putTask(record("a", TaskStatus.RUNNING)); putTask(record("b", TaskStatus.RUNNING)) }
            for (id in listOf("a", "b")) runner.park(lease, id, empty, TaskWait.Sleep(signal = "key"))
            runner.signal(lease, "a", "wrong", empty)
            assertEquals(TaskStatus.SLEEPING, store.lookupTask("session", "a")!!.status)
            runner.signal(lease, "a", "key", empty)
            assertEquals(TaskStatus.REQUESTED, store.lookupTask("session", "a")!!.status)
            assertEquals(TaskStatus.SLEEPING, store.lookupTask("session", "b")!!.status)
        }
    }

    @Test fun allAndAnyJoinsWakeInsideTheChildsCompletionCommit() = runTest {
        for (policy in JoinPolicy.entries) MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            val runner = StoreTaskRunner(store)
            store.commit(lease) {
                putTask(record("parent", TaskStatus.RUNNING))
                putTask(record("a", TaskStatus.RUNNING, owner = "parent"))
                putTask(record("b", TaskStatus.RUNNING, owner = "parent"))
            }
            runner.park(lease, "parent", empty, TaskWait.Children(setOf("a", "b"), policy))
            runner.resumeUnfinished(lease)
            assertEquals(TaskStatus.WAITING, store.lookupTask("session", "parent")!!.status)
            runner.claim(lease, "a")
            val before = store.cursor("session")!!.seq
            runner.complete(lease, "a", empty)
            assertEquals(before + 1, store.cursor("session")!!.seq)
            assertEquals(if (policy == JoinPolicy.ANY) TaskStatus.REQUESTED else TaskStatus.WAITING, store.lookupTask("session", "parent")!!.status)
            runner.claim(lease, "b")
            runner.complete(lease, "b", empty)
            assertEquals(TaskStatus.REQUESTED, store.lookupTask("session", "parent")!!.status)
        }
    }

    @Test fun aCompletingParentDrainsOrdinaryChildrenAndDoesNotWaitForBackgroundWork() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            val runner = StoreTaskRunner(store)
            store.commit(lease) {
                putTask(record("parent", TaskStatus.RUNNING))
                putTask(record("child", TaskStatus.RUNNING, owner = "parent"))
                putTask(record("background", TaskStatus.RUNNING, owner = "parent", background = true))
            }
            val result = buildJsonObject { put("result", "kept") }
            runner.complete(lease, "parent", result)
            assertEquals(TaskStatus.COMPLETING, store.lookupTask("session", "parent")!!.status)
            runner.complete(lease, "child", empty)
            assertEquals(TaskStatus.COMPLETED, store.lookupTask("session", "parent")!!.status)
            assertEquals(result, store.lookupTask("session", "parent")!!.checkpoint)
            assertEquals(listOf("background"), store.unfinishedTasks("session").map { it.id })
            assertFalse(runner.signal(lease, "parent", "late", empty))
        }
    }

    @Test fun completionCommitsDocumentWritesWithTheTaskBoundary() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            val runner = StoreTaskRunner(store)
            store.commit(lease) { putTask(record("tool", TaskStatus.RUNNING)) }
            val result = buildJsonObject { put("text", "ok") }
            val ref = DocumentRef("tool-result", "session", "tool")

            runner.complete(
                lease,
                "tool",
                result,
                documents = listOf(DurableDocumentWrite(ref, result)),
            )

            assertEquals(result, store.readDocument("session", ref))
            assertEquals(TaskStatus.COMPLETED, store.lookupTask("session", "tool")!!.status)
        }
    }

    @Test fun joiningUnknownOrUnownedChildrenFailsWithoutChangingState() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            val runner = StoreTaskRunner(store)
            store.commit(lease) { putTask(record("parent", TaskStatus.RUNNING)); putTask(record("unowned")) }
            for (child in listOf("unknown", "unowned")) assertFails {
                runner.park(lease, "parent", empty, TaskWait.Children(setOf(child)))
            }
            assertEquals(TaskStatus.RUNNING, store.lookupTask("session", "parent")!!.status)
        }
    }

    @Test fun aLateCheckpointOrResultCannotResurrectACancelledTask() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            val runner = StoreTaskRunner(store)
            store.commit(lease) { putTask(record("task", TaskStatus.RUNNING)) }
            runner.cancelTree(lease, "task")
            runner.checkpoint(lease, "task", empty)
            assertFails { runner.complete(lease, "task", empty) }
            assertNull(runner.claim(lease, "task"))
            assertEquals(TaskStatus.CANCELLED, store.lookupTask("session", "task")!!.status)
        }
    }

    @Test fun interruptIsIdempotentAndCannotOverwriteCancellationOrCompletion() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            val runner = StoreTaskRunner(store)
            store.commit(lease) { putTask(record("task", TaskStatus.RUNNING)) }
            assertTrue(runner.interrupt(lease, "task", buildJsonObject { put("error", "crash") }))
            assertFalse(runner.interrupt(lease, "task", buildJsonObject { put("error", "late") }))
            assertEquals(TaskStatus.INTERRUPTED, store.lookupTask("session", "task")!!.status)
            assertEquals(buildJsonObject { put("error", "crash") }, store.lookupTask("session", "task")!!.checkpoint)

            store.commit(lease) { putTask(record("cancelled", TaskStatus.RUNNING)) }
            runner.cancelTree(lease, "cancelled")
            val cancelled = store.lookupTask("session", "cancelled")!!
            assertEquals(TaskStatus.CANCELLED, cancelled.status)
            assertFalse(runner.interrupt(lease, "cancelled", buildJsonObject { put("error", "late") }))
            assertEquals(cancelled, store.lookupTask("session", "cancelled"))

            store.commit(lease) { putTask(record("done", TaskStatus.RUNNING)) }
            runner.complete(lease, "done", empty)
            assertFalse(runner.interrupt(lease, "done", buildJsonObject { put("error", "late") }))
            assertEquals(TaskStatus.COMPLETED, store.lookupTask("session", "done")!!.status)
            assertEquals(empty, store.lookupTask("session", "done")!!.checkpoint)
        }
    }

    @Test fun taskFromAnotherSessionRollsBackTheWholeCommit() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            assertFails { store.commit(lease) { putTask(record("one")); putTask(record("two").copy(sessionId = "other")) } }
            assertEquals(emptyList(), store.unfinishedTasks("session"))
        }
    }

    @Test fun completedTasksAndLegacyCheckpointKeysRoundTripWithoutAnEnvelope() {
        for (status in TaskStatus.entries.filter { it != TaskStatus.WAITING && it != TaskStatus.SLEEPING }) {
            val checkpoint = buildJsonObject { put("checkpoint", empty); put("policy", "legacy"); put("children", "opaque") }
            val record = record("task", status).copy(checkpoint = checkpoint)
            assertEquals(checkpoint, record.storedCheckpoint())
            assertEquals(record, restoreTask(record.id, record.sessionId, record.kind, null, false, record.replay, checkpoint, status))
        }
    }

    @Test fun receiptCompletionCommitsTaskDocumentAndReceiptTogether() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            val runner = StoreTaskRunner(store)
            store.commit(lease) { putTask(record("task", TaskStatus.RUNNING)) }
            val args = buildJsonObject { put("cmd", "run") }
            assertNull(store.claimReceipt(lease, DurableReceipt("attempt", "task", "sig-1", args)))
            val evidence = buildJsonObject { put("exit", 0) }
            val ref = DocumentRef("execution-evidence", "session", "task")

            runner.complete(
                lease,
                "task",
                evidence,
                documents = listOf(DurableDocumentWrite(ref, evidence)),
                receipt = ReceiptMutation.Complete("attempt", "task", "sig-1", evidence),
            )

            assertEquals(TaskStatus.COMPLETED, store.lookupTask("session", "task")!!.status)
            assertEquals(evidence, store.readDocument("session", ref))
            val receipt = assertNotNull(store.lookupReceipt("session", "attempt", "task"))
            assertEquals(evidence, receipt.result)
            assertEquals(emptyList(), store.unfinishedTasks("session"))
        }
    }

    @Test fun rejectedReceiptSignatureRollsBackTaskReceiptAndDocuments() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            val runner = StoreTaskRunner(store)
            store.commit(lease) { putTask(record("task", TaskStatus.RUNNING)) }
            val args = buildJsonObject { put("cmd", "run") }
            store.claimReceipt(lease, DurableReceipt("attempt", "task", "sig-1", args))
            val evidence = buildJsonObject { put("exit", 0) }
            val ref = DocumentRef("execution-evidence", "session", "task")

            assertFails {
                runner.complete(
                    lease,
                    "task",
                    evidence,
                    documents = listOf(DurableDocumentWrite(ref, evidence)),
                    receipt = ReceiptMutation.Complete("attempt", "task", "wrong-signature", evidence),
                )
            }

            assertEquals(TaskStatus.RUNNING, store.lookupTask("session", "task")!!.status)
            assertNull(store.readDocument("session", ref))
            val receipt = assertNotNull(store.lookupReceipt("session", "attempt", "task"))
            assertNull(receipt.result)
            assertEquals("sig-1", receipt.signature)
        }
    }

    @Test fun lateReceiptCompletionAfterCancellationFailsWithoutEvidence() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            val runner = StoreTaskRunner(store)
            store.commit(lease) { putTask(record("task", TaskStatus.RUNNING)) }
            val args = buildJsonObject { put("cmd", "run") }
            store.claimReceipt(lease, DurableReceipt("attempt", "task", "sig-1", args))
            runner.cancelTree(lease, "task")
            val evidence = buildJsonObject { put("exit", 0) }
            val ref = DocumentRef("execution-evidence", "session", "task")

            assertFails {
                runner.complete(
                    lease,
                    "task",
                    evidence,
                    documents = listOf(DurableDocumentWrite(ref, evidence)),
                    receipt = ReceiptMutation.Complete("attempt", "task", "sig-1", evidence),
                )
            }

            assertEquals(TaskStatus.CANCELLED, store.lookupTask("session", "task")!!.status)
            assertNull(store.readDocument("session", ref))
            assertNull(store.lookupReceipt("session", "attempt", "task")!!.result)
        }
    }

    @Test fun executionEvidenceFromAnotherSessionOrTaskIsRejected() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            val runner = StoreTaskRunner(store)
            store.commit(lease) { putTask(record("task", TaskStatus.RUNNING)); putTask(record("other", TaskStatus.RUNNING)) }
            val evidence = buildJsonObject { put("exit", 0) }
            for (ref in listOf(
                DocumentRef("execution-evidence", "other-session", "task"),
                DocumentRef("execution-evidence", "session", "other"),
            )) {
                assertFails {
                    runner.complete(lease, "task", evidence, documents = listOf(DurableDocumentWrite(ref, evidence)))
                }
                assertNull(store.readDocument("session", ref))
            }
            assertEquals(TaskStatus.RUNNING, store.lookupTask("session", "task")!!.status)
        }
    }

    @Test fun capturedTransactionCannotReadOutsideItsLock() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = open(store)
            var captured: DurableTransaction? = null
            store.commit(lease) { captured = this; putTask(record("task")) }
            assertNotNull(captured)
            assertFails { captured.task("task") }
            assertFails { captured.activeTasks() }
            assertFails { captured.document(DocumentRef("kind", "scope", "id")) }
        }
    }
}
