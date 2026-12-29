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
            assertFailsWith<IllegalStateException> { store.acquire("sess1", "writer-b", 5_000) }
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
            assertFailsWith<IllegalStateException> { store.acquire("sess1", "writer-b", 100) }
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
