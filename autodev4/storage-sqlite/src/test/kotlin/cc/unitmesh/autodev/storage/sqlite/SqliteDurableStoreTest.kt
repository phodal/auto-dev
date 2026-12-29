package cc.unitmesh.autodev.storage.sqlite

import cc.unitmesh.autodev.durable.DurableBinding
import cc.unitmesh.autodev.durable.DurableReceipt
import cc.unitmesh.autodev.durable.JoinPolicy
import cc.unitmesh.autodev.durable.ReplayPolicy
import cc.unitmesh.autodev.durable.TaskKind
import cc.unitmesh.autodev.durable.TaskRecord
import cc.unitmesh.autodev.durable.TaskStatus
import cc.unitmesh.autodev.durable.TaskWait
import cc.unitmesh.autodev.durable.requiredText
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqliteDurableStoreTest {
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

    private fun fixture(test: suspend (SqliteDurableStore, java.nio.file.Path) -> Unit) = runTest {
        val dir = Files.createTempDirectory("autodev-sqlite-")
        val path = dir.resolve("autodev.sqlite")
        try {
            SqliteDurableStore.open(path).use { test(it, path) }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun walTransactionsPersistJournalSelectionAndReceiptsAcrossReopen() = fixture { store, path ->
        val lease = store.acquire("sess1", "writer-a")
        store.bind(lease, binding, header)
        store.commit(lease) {
            appendEntry(entry("root", null))
            appendEntry(entry("child", "root"))
            select("root")
            putUnknownReceipt(DurableReceipt("attempt", "c1", "sig", buildJsonObject { put("tool", "edit") }))
        }
        store.commit(lease) {
            completeReceipt("attempt", "c1", "sig", buildJsonObject { put("ok", true) })
        }
        lease.release()
        store.close()
        SqliteDurableStore.open(path).use { reopened ->
            val snapshot = checkNotNull(reopened.load("sess1"))
            assertEquals(listOf("root", "child"), snapshot.entries.map { it.requiredText("id") })
            assertEquals("root", snapshot.leafId)
            val receipt = checkNotNull(reopened.lookupReceipt("sess1", "attempt", "c1"))
            assertEquals(JsonPrimitive(true), receipt.result!!["ok"])
            val next = reopened.acquire("sess1", "writer-b")
            assertEquals(2, next.token.value)
        }
    }

    @Test fun rejectsStaleWritersDuplicateIdsAndInvalidParentsAtomically() = fixture { store, _ ->
        val first = store.acquire("sess1", "writer-a")
        store.bind(first, binding, header)
        store.commit(first) { appendEntry(entry("root", null)) }
        first.release()
        val second = store.acquire("sess1", "writer-b")
        assertFailsWith<IllegalStateException> {
            store.commit(first) { appendEntry(entry("stale", "root")) }
        }
        assertFails {
            store.commit(second) {
                appendEntry(entry("child", "root"))
                appendEntry(entry("orphan", "missing"))
                putUnknownReceipt(DurableReceipt("attempt", "c1", "sig", buildJsonObject { put("tool", "edit") }))
                select("child")
            }
        }
        assertEquals(listOf("root"), store.load("sess1")!!.entries.map { it.requiredText("id") })
        assertNull(store.lookupReceipt("sess1", "attempt", "c1"))
        assertFails {
            store.commit(second) { appendEntry(entry("root", null)) }
        }
        assertEquals(1, store.load("sess1")!!.entries.size)
    }

    @Test fun receiptUnknownAndConflictSurviveRestart() = fixture { store, path ->
        val lease = store.acquire("sess1", "writer-a")
        store.bind(lease, binding, header)
        store.commit(lease) {
            putUnknownReceipt(DurableReceipt("attempt", "pending", "sig", buildJsonObject { put("tool", "edit") }))
            putUnknownReceipt(DurableReceipt("attempt", "done", "sig", buildJsonObject { put("tool", "write") }))
        }
        store.commit(lease) {
            completeReceipt("attempt", "done", "sig", buildJsonObject { put("text", "ok") })
        }
        lease.release()
        store.close()
        SqliteDurableStore.open(path).use { reopened ->
            assertNull(reopened.lookupReceipt("sess1", "attempt", "pending")!!.result)
            assertEquals("ok", reopened.lookupReceipt("sess1", "attempt", "done")!!.result!!["text"]!!.let {
                (it as JsonPrimitive).content
            })
            val next = reopened.acquire("sess1", "writer-b")
            assertFails {
                reopened.commit(next) {
                    putUnknownReceipt(DurableReceipt("attempt", "pending", "other", buildJsonObject { put("tool", "edit") }))
                }
            }
        }
    }

    @Test fun twoConnectionsCannotHoldTheSameLease() = fixture { store, path ->
        store.acquire("sess1", "writer-a", 30_000)
        SqliteDurableStore.open(path).use { other ->
            assertFailsWith<IllegalStateException> { other.acquire("sess1", "writer-b", 30_000) }
        }
    }

    @Test fun expiredLeaseAllowsHandoff() = runTest {
        val dir = Files.createTempDirectory("autodev-sqlite-expiry-")
        var now = 1_000L
        try {
            SqliteDurableStore.open(dir.resolve("autodev.sqlite")) { now }.use { store ->
                val first = store.acquire("sess1", "writer-a", 100)
                store.bind(first, binding, header)
                now = 1_200
                val second = store.acquire("sess1", "writer-b", 100)
                assertTrue(second.token.value > first.token.value)
                assertFailsWith<IllegalStateException> {
                    store.commit(first) { appendEntry(entry("stale", null)) }
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun parkedTaskWaitsRoundTripAcrossReopen() = runTest {
        val dir = Files.createTempDirectory("autodev-sqlite-waits-")
        val path = dir.resolve("autodev.sqlite")
        try {
            SqliteDurableStore.open(path).use { store ->
                val lease = store.acquire("sess1", "writer-a")
                store.bind(lease, binding, header)
                store.commit(lease) {
                    putTask(
                        TaskRecord(
                            "join", "sess1", TaskKind.EXTENSION, replay = ReplayPolicy.SAFE,
                            checkpoint = buildJsonObject { put("phase", "join") }, status = TaskStatus.WAITING,
                            wait = TaskWait.Children(setOf("left", "right"), JoinPolicy.ALL),
                        )
                    )
                    putTask(
                        TaskRecord(
                            "timer", "sess1", TaskKind.EXTENSION, replay = ReplayPolicy.SAFE,
                            checkpoint = buildJsonObject { put("phase", "timer") }, status = TaskStatus.SLEEPING,
                            wait = TaskWait.Sleep(untilMillis = 4_200, signal = "wake"),
                        )
                    )
                }
                lease.release()
            }
            SqliteDurableStore.open(path).use { reopened ->
                val join = checkNotNull(reopened.lookupTask("sess1", "join"))
                assertEquals(TaskStatus.WAITING, join.status)
                assertEquals(TaskWait.Children(setOf("left", "right"), JoinPolicy.ALL), join.wait)
                assertEquals("join", join.checkpoint["phase"]!!.let { (it as JsonPrimitive).content })

                val timer = checkNotNull(reopened.lookupTask("sess1", "timer"))
                assertEquals(TaskStatus.SLEEPING, timer.status)
                assertEquals(TaskWait.Sleep(4_200, "wake"), timer.wait)
                assertEquals("timer", timer.checkpoint["phase"]!!.let { (it as JsonPrimitive).content })
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
