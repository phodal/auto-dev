package cc.unitmesh.autodev.storage.postgres

import cc.unitmesh.autodev.durable.DocumentRef
import cc.unitmesh.autodev.durable.DurableBinding
import cc.unitmesh.autodev.durable.DurableDocumentWrite
import cc.unitmesh.autodev.durable.DurableReceipt
import cc.unitmesh.autodev.durable.MemoKey
import cc.unitmesh.autodev.durable.ReceiptMutation
import cc.unitmesh.autodev.durable.ReplayPolicy
import cc.unitmesh.autodev.durable.SessionLease
import cc.unitmesh.autodev.durable.SessionLeaseHeldException
import cc.unitmesh.autodev.durable.StoreTaskRunner
import cc.unitmesh.autodev.durable.TaskKind
import cc.unitmesh.autodev.durable.TaskRecord
import cc.unitmesh.autodev.durable.TaskStatus
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val LEASE_T0: Long = 1_700_000_000_000
private const val LEASE_MILLIS: Long = 30_000
private const val RECEIPT_TASK_ID: String = "tool-evidence"
private const val RECEIPT_ATTEMPT_ID: String = "attempt-evidence"

class PostgresContractTest {
    @Test fun schemaDeclaresLeaseJournalReceiptMemoAndTaskTables() {
        val ddl = PostgresSchema.statements.joinToString("\n")
        for (table in listOf("sessions", "journal", "receipts", "tasks", "memos", "documents", "submissions")) {
            assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS $table"), table)
        }
        assertTrue(ddl.contains("fencing_token"))
        assertTrue(ddl.contains("lease_owner"))
        assertTrue(
            cc.unitmesh.autodev.durable.DurableStore::class.java.isAssignableFrom(PostgresDurableStore::class.java)
        )
    }

    @Test fun livePostgresHonorsFencingAndIdempotentSubmissionWhenConfigured() = runTest {
        val url = System.getenv("AUTODEV_POSTGRES_URL").orEmpty()
        assumeTrue("Set AUTODEV_POSTGRES_URL to run the live PostgreSQL contract", url.isNotBlank())
        val sessionId = "pg-sess-${System.nanoTime()}"
        val binding = DurableBinding("owner", sessionId, "local", "/workspace")
        val header = buildJsonObject {
            put("type", "session")
            put("id", sessionId)
            put("version", 3)
            put("cwd", "/workspace")
        }
        val noteEntry = buildJsonObject {
            put("type", "custom")
            put("id", "root")
            put("parentId", JsonNull)
            put("customType", "note")
        }
        val intent = buildJsonObject { put("tool", "edit") }
        val memoValue = buildJsonObject { put("allow", true) }
        val submission = buildJsonObject {
            put("requestId", "req-1")
            put("attemptId", "attempt-1")
            put("text", "hello")
        }
        val document = buildJsonObject { put("body", "spec") }
        val documentRef = DocumentRef("spec", sessionId, "doc-1")
        val taskId = "tool-c1"
        var now = LEASE_T0

        PostgresDurableStore.open(url) { now }.use { writerA ->
            val first = writerA.acquire(sessionId, "writer-a", LEASE_MILLIS)
            writerA.bind(first, binding, header)
            writerA.commit(first) {
                appendEntry(noteEntry)
                select("root")
                putUnknownReceipt(DurableReceipt("durable", "c1", "sig", intent))
                putTask(
                    TaskRecord(
                        taskId, sessionId, TaskKind.TOOL_CALL, replay = ReplayPolicy.AT_MOST_ONCE,
                        checkpoint = buildJsonObject { put("call", "c1") }, status = TaskStatus.REQUESTED,
                    )
                )
                putMemo(MemoKey(taskId, "approve"), memoValue)
                putDocument(documentRef, document)
                recordSubmission("req-1", submission)
            }
            val runnerA = StoreTaskRunner(writerA) { now }
            assertEquals(taskId, runnerA.claim(first, taskId)?.id)

            PostgresDurableStore.open(url) { now }.use { writerB ->
                val conflict = assertFailsWith<SessionLeaseHeldException> {
                    writerB.acquire(sessionId, "writer-b", LEASE_MILLIS)
                }
                assertEquals("Session already has an active writer", conflict.message)
                now = LEASE_T0 + LEASE_MILLIS + 1
                val second = writerB.acquire(sessionId, "writer-b", LEASE_MILLIS)
                assertTrue(second.token.value > first.token.value)

                val dataBefore = assertNotNull(writerB.load(sessionId))
                val cursorBefore = writerB.cursor(sessionId)
                val staleMemo = MemoKey(taskId, "stale")
                assertFailsWith<IllegalStateException> {
                    writerA.commit(first) {
                        appendEntry(
                            buildJsonObject {
                                put("type", "custom")
                                put("id", "late")
                                put("parentId", "root")
                                put("customType", "stale-write")
                            }
                        )
                        putMemo(staleMemo, buildJsonObject { put("rejected", true) })
                    }
                }
                assertEquals(dataBefore, writerB.load(sessionId))
                assertEquals(cursorBefore, writerB.cursor(sessionId))
                assertNull(writerB.getMemo(sessionId, staleMemo))
                assertFalse(first.renew())

                val runnerB = StoreTaskRunner(writerB) { now }
                runnerB.resumeUnfinished(second)
                assertEquals(TaskStatus.INTERRUPTED, writerB.lookupTask(sessionId, taskId)?.status)
                val receipt = assertNotNull(writerB.lookupReceipt(sessionId, "durable", "c1"))
                assertEquals("sig", receipt.signature)
                assertNull(receipt.result)
                assertTrue(writerB.unfinishedTasks(sessionId).isEmpty())
                verifyAtomicReceiptCompletion(writerB, runnerB, second, sessionId)

                assertNull(runnerB.claim(second, taskId))
                assertEquals(submission, writerB.findSubmission(sessionId, "req-1"))
                writerB.commit(second) { recordSubmission("req-1", submission) }
                assertEquals(1, writerB.readEntries(sessionId).size)
                second.release()
            }
        }

        PostgresDurableStore.open(url) { now }.use { reopened ->
            val snapshot = assertNotNull(reopened.load(sessionId))
            assertEquals(binding, snapshot.binding)
            assertEquals(header, snapshot.header)
            assertEquals("root", snapshot.leafId)
            assertEquals(listOf(noteEntry), snapshot.entries)
            val reopenedTask = assertNotNull(reopened.lookupTask(sessionId, taskId))
            assertEquals(TaskStatus.INTERRUPTED, reopenedTask.status)
            assertEquals(ReplayPolicy.AT_MOST_ONCE, reopenedTask.replay)
            assertEquals("c1", (reopenedTask.checkpoint["call"] as JsonPrimitive).content)
            val receipt = assertNotNull(reopened.lookupReceipt(sessionId, "durable", "c1"))
            assertEquals(intent, receipt.intent)
            assertNull(receipt.result)
            assertEquals(memoValue, reopened.getMemo(sessionId, MemoKey(taskId, "approve")))
            assertEquals(document, reopened.readDocument(sessionId, documentRef))
            assertEquals(submission, reopened.findSubmission(sessionId, "req-1"))
            assertEquals(TaskStatus.COMPLETED, reopened.lookupTask(sessionId, RECEIPT_TASK_ID)?.status)
            val evidenceRef = DocumentRef("execution-evidence", sessionId, RECEIPT_TASK_ID)
            assertEquals(receiptEvidence(), reopened.readDocument(sessionId, evidenceRef))
            val completedReceipt = assertNotNull(
                reopened.lookupReceipt(sessionId, RECEIPT_ATTEMPT_ID, RECEIPT_TASK_ID)
            )
            assertEquals(receiptEvidence(), completedReceipt.result)
        }
    }

    /**
     * Verifies that StoreTaskRunner.complete commits the task, receipts, and documents atomically:
     * a rejected signature must roll everything back, while the matching signature commits all of it.
     */
    private suspend fun verifyAtomicReceiptCompletion(
        store: PostgresDurableStore,
        runner: StoreTaskRunner,
        lease: SessionLease,
        sessionId: String,
    ) {
        val taskId = RECEIPT_TASK_ID
        val attemptId = RECEIPT_ATTEMPT_ID
        val signature = "sig-evidence"
        val intent = buildJsonObject { put("tool", "run") }
        val evidence = receiptEvidence()
        val evidenceRef = DocumentRef("execution-evidence", sessionId, taskId)

        store.commit(lease) {
            putTask(
                TaskRecord(
                    taskId, sessionId, TaskKind.TOOL_CALL, replay = ReplayPolicy.AT_MOST_ONCE,
                    checkpoint = buildJsonObject { put("call", "c2") }, status = TaskStatus.RUNNING,
                )
            )
            putUnknownReceipt(DurableReceipt(attemptId, taskId, signature, intent))
        }

        // A mismatched signature must roll back the completion, documents, and receipt together.
        assertFailsWith<IllegalStateException> {
            runner.complete(
                lease,
                taskId,
                evidence,
                documents = listOf(DurableDocumentWrite(evidenceRef, evidence)),
                receipt = ReceiptMutation.Complete(attemptId, taskId, "wrong-signature", evidence),
            )
        }
        assertEquals(TaskStatus.RUNNING, store.lookupTask(sessionId, taskId)?.status)
        assertNull(store.readDocument(sessionId, evidenceRef))
        val reserved = assertNotNull(store.lookupReceipt(sessionId, attemptId, taskId))
        assertNull(reserved.result)
        assertEquals(signature, reserved.signature)

        runner.complete(
            lease,
            taskId,
            evidence,
            documents = listOf(DurableDocumentWrite(evidenceRef, evidence)),
            receipt = ReceiptMutation.Complete(attemptId, taskId, signature, evidence),
        )
        assertEquals(TaskStatus.COMPLETED, store.lookupTask(sessionId, taskId)?.status)
        assertEquals(evidence, store.readDocument(sessionId, evidenceRef))
        val completed = assertNotNull(store.lookupReceipt(sessionId, attemptId, taskId))
        assertEquals(evidence, completed.result)
    }

    private fun receiptEvidence() = buildJsonObject { put("exit", 0) }
}
