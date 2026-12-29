package cc.unitmesh.autodev.durable

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MemoryDurableStoreTest {
    private val binding = DurableBinding("owner", "sess1", "local", "/workspace")
    private val header = buildJsonObject {
        put("type", "session")
        put("id", "sess1")
        put("version", 3)
        put("cwd", "/workspace")
    }

    private fun entry(id: String, parent: String?) = buildJsonObject {
        put("type", "custom")
        put("id", id)
        put("parentId", parent?.let(::JsonPrimitive) ?: JsonNull)
        put("customType", "note")
    }

    private fun receipt(call: String = "c1", signature: String = "sig") = DurableReceipt(
        "attempt", call, signature, buildJsonObject { put("tool", "edit") }
    )

    @Test fun acquireIncrementsFencingTokensAndRejectsASecondOwner() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val first = store.acquire("sess1", "writer-a", 5_000)
            assertEquals(1, first.token.value)
            val conflict = assertFailsWith<SessionLeaseHeldException> {
                store.acquire("sess1", "writer-b", 5_000)
            }
            // The typed contract keeps the legacy message stable for existing callers.
            assertEquals("Session already has an active writer", conflict.message)
            first.release()
            val second = store.acquire("sess1", "writer-b", 5_000)
            assertEquals(2, second.token.value)
            assertFailsWith<IllegalStateException> {
                store.commit(first) { appendEntry(entry("a", null)) }
            }
        }
    }

    @Test fun expiredLeaseCanBeTakenOverAndTheOldWriterIsFenced() = runTest {
        var now = 1_000L
        MemoryDurableStore { now }.use { store ->
            val first = store.acquire("sess1", "writer-a", 100)
            store.bind(first, binding, header)
            now = 1_200
            val second = store.acquire("sess1", "writer-b", 100)
            assertEquals(2, second.token.value)
            assertFailsWith<IllegalStateException> {
                store.commit(first) { appendEntry(entry("stale", null)) }
            }
            store.commit(second) { appendEntry(entry("fresh", null)) }
            assertEquals(listOf("fresh"), store.load("sess1")!!.entries.map { it.requiredText("id") })
        }
    }

    @Test fun heartbeatExtendsTheLeaseUntilRelease() = runTest {
        var now = 1_000L
        MemoryDurableStore { now }.use { store ->
            val lease = store.acquire("sess1", "writer-a", 100)
            now = 1_050
            assertTrue(lease.renew())
            now = 1_120
            assertFailsWith<SessionLeaseHeldException> { store.acquire("sess1", "writer-b", 100) }
            lease.release()
            assertFalse(lease.renew())
            store.acquire("sess1", "writer-b", 100)
        }
    }

    @Test fun commitPersistsJournalSelectionAndReceiptsTogether() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = store.acquire("sess1", "writer-a")
            store.bind(lease, binding, header)
            store.commit(lease) {
                appendEntry(entry("root", null))
                appendEntry(entry("child", "root"))
                select("root")
                putUnknownReceipt(receipt())
            }
            val snapshot = checkNotNull(store.load("sess1"))
            assertEquals(listOf("root", "child"), snapshot.entries.map { it.requiredText("id") })
            assertEquals("root", snapshot.leafId)
            assertEquals(1, snapshot.seq)
            assertNull(store.lookupReceipt("sess1", "attempt", "c1")!!.result)
            store.commit(lease) {
                completeReceipt("attempt", "c1", "sig", buildJsonObject { put("ok", true) })
            }
            assertEquals(JsonPrimitive(true), store.lookupReceipt("sess1", "attempt", "c1")!!.result!!["ok"])
        }
    }

    @Test fun journalSeqsStayContiguousPerRowAcrossSelectionOnlyCommit() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = store.acquire("sess1", "writer-a")
            store.bind(lease, binding, header)
            // One transaction with two entries assigns consecutive row seqs.
            store.commit(lease) {
                appendEntry(entry("root", null))
                appendEntry(entry("child", "root"))
            }
            assertEquals(listOf(1L, 2L), store.readEntries("sess1").map { it.seq })
            assertEquals(2L, store.cursor("sess1")!!.journalSeq)
            // A selection-only commit advances the revision but appends no journal rows.
            store.commit(lease) { select("root") }
            assertEquals(2, store.cursor("sess1")!!.seq)
            assertEquals(2L, store.cursor("sess1")!!.journalSeq)
            assertEquals(2L, store.load("sess1")!!.journalSeq)
            // The following append continues the row sequence without skipping a number.
            store.commit(lease) { appendEntry(entry("tail", "child")) }
            val snapshot = checkNotNull(store.load("sess1"))
            assertEquals(listOf(1L, 2L, 3L), store.readEntries("sess1").map { it.seq })
            assertEquals(listOf("root", "child", "tail"), snapshot.entries.map { it.requiredText("id") })
            assertEquals(3, snapshot.seq)
            assertEquals(3L, snapshot.journalSeq)
            assertEquals(3L, store.cursor("sess1")!!.journalSeq)
            // Exclusive cursor reads return only rows strictly after the given seq.
            assertEquals(listOf(3L), store.readEntries("sess1", fromSeq = 2).map { it.seq })
            assertTrue(store.readEntries("sess1", fromSeq = 3).isEmpty())
        }
    }

    @Test fun failedCommitLeavesNoPartialJournalOrReceipt() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = store.acquire("sess1", "writer-a")
            store.bind(lease, binding, header)
            store.commit(lease) { appendEntry(entry("root", null)) }
            assertFails {
                store.commit(lease) {
                    appendEntry(entry("child", "root"))
                    appendEntry(entry("orphan", "missing"))
                    putUnknownReceipt(receipt())
                    select("child")
                }
            }
            val snapshot = checkNotNull(store.load("sess1"))
            assertEquals(listOf("root"), snapshot.entries.map { it.requiredText("id") })
            assertNull(snapshot.leafId)
            assertNull(store.lookupReceipt("sess1", "attempt", "c1"))
            assertFails {
                store.commit(lease) {
                    appendEntry(entry("root", null))
                    select("root")
                }
            }
            assertEquals(1, store.load("sess1")!!.entries.size)
        }
    }

    @Test fun receiptConflictAndReleaseMatchHostSemantics() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = store.acquire("sess1", "writer-a")
            store.bind(lease, binding, header)
            store.commit(lease) { putUnknownReceipt(receipt()) }
            store.commit(lease) { putUnknownReceipt(receipt()) }
            assertFails {
                store.commit(lease) { putUnknownReceipt(receipt(signature = "other")) }
            }
            store.commit(lease) { releaseReceipt("attempt", "c1", "sig") }
            assertNull(store.lookupReceipt("sess1", "attempt", "c1"))
        }
    }

    @Test fun submissionInsideCommitSeesOwnWritesAndRollsBackOnFailure() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = store.acquire("sess1", "writer-a")
            store.bind(lease, binding, header)
            val first = buildJsonObject { put("request", "r1") }
            val latest = buildJsonObject { put("request", "r1"); put("status", "completed") }
            store.commit(lease) {
                recordSubmission("r1", first)
                assertEquals(first, submission("r1"))
                recordSubmission("r1", latest)
                assertEquals(latest, submission("r1"))
                assertNull(submission("r2"))
            }
            // Committed writes are visible to later transactions and to plain reads.
            assertEquals(latest, store.findSubmission("sess1", "r1"))
            store.commit(lease) {
                assertEquals(latest, submission("r1"))
            }
            val rolledBack = buildJsonObject { put("request", "r2") }
            assertFailsWith<IllegalArgumentException> {
                store.commit(lease) {
                    recordSubmission("r2", rolledBack)
                    assertEquals(rolledBack, submission("r2"))
                    require(false) { "abort the transaction" }
                }
            }
            assertNull(store.findSubmission("sess1", "r2"))
            assertEquals(latest, store.findSubmission("sess1", "r1"))
        }
    }

    @Test fun missingParentIdIsRejectedAndAtomicClaimReturnsPreviousState() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = store.acquire("sess1", "writer-a")
            store.bind(lease, binding, header)
            assertFails {
                store.commit(lease) {
                    appendEntry(buildJsonObject {
                        put("type", "custom")
                        put("id", "root")
                        put("customType", "note")
                    })
                }
            }
            assertNull(store.claimReceipt(lease, receipt()))
            assertEquals("sig", store.claimReceipt(lease, receipt())!!.signature)
        }
    }
}
