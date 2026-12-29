package cc.unitmesh.autodev.storage.sqlite

import cc.unitmesh.autodev.durable.DurableBinding
import cc.unitmesh.autodev.durable.DurableReceipt
import cc.unitmesh.autodev.durable.JoinPolicy
import cc.unitmesh.autodev.durable.ReplayPolicy
import cc.unitmesh.autodev.durable.SessionLeaseHeldException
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

    // Holds a real write transaction open on its own connection, then rolls it back.
    private suspend fun beginHeldWrite(path: java.nio.file.Path, sessionId: String, block: suspend () -> Unit) {
        java.sql.DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { held ->
            held.autoCommit = true
            held.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            try {
                held.prepareStatement("UPDATE sessions SET seq = seq WHERE session_id = ?").use { statement ->
                    statement.setString(1, sessionId)
                    check(statement.executeUpdate() == 1) { "Write lock probe did not reach the row" }
                }
                block()
            } finally {
                held.createStatement().use { it.execute("ROLLBACK") }
            }
        }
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
            val conflict = assertFailsWith<SessionLeaseHeldException> {
                other.acquire("sess1", "writer-b", 30_000)
            }
            assertEquals("Session already has an active writer", conflict.message)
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

    @Test fun readOnlyViewReadsActiveWalAndNeverWrites() = runTest {
        val dir = Files.createTempDirectory("autodev-sqlite-readonly-")
        try {
            val path = dir.resolve("auto dev #1?x.sqlite")
            SqliteDurableStore.open(path).use { writer ->
                val lease = writer.acquire("sess1", "writer-a")
                writer.bind(lease, binding, header)
                writer.commit(lease) {
                    appendEntry(entry("root", null))
                    select("root")
                    putUnknownReceipt(DurableReceipt("attempt", "c1", "sig", buildJsonObject { put("tool", "edit") }))
                    putTask(
                        TaskRecord(
                            "task", "sess1", TaskKind.EXTENSION, replay = ReplayPolicy.SAFE,
                            checkpoint = buildJsonObject { put("phase", "run") }, status = TaskStatus.RUNNING,
                        )
                    )
                }
                // A second writer slot is free in the database while the first writer still holds its lease.
                writer.acquire("sess2", "writer-b").release()

                SqliteDurableStore.openReadOnly(path).use { reader ->
                    val snapshot = checkNotNull(reader.load("sess1"))
                    assertEquals(listOf("root"), snapshot.entries.map { it.requiredText("id") })
                    assertEquals("root", snapshot.leafId)
                    assertEquals(1L, snapshot.seq)
                    assertEquals(1L, snapshot.journalSeq)
                    assertEquals(1L, reader.cursor("sess1")!!.seq)
                    assertEquals(1L, reader.cursor("sess1")!!.journalSeq)
                    assertEquals(listOf("c1"), reader.listReceipts("sess1").map { it.callId })
                    assertEquals("c1", reader.lookupReceipt("sess1", "attempt", "c1")!!.callId)
                    assertEquals(TaskStatus.RUNNING, reader.lookupTask("sess1", "task")!!.status)
                    assertEquals(listOf("task"), reader.unfinishedTasks("sess1").map { it.id })

                    // WAL readers use the last committed snapshot while another connection holds
                    // a write transaction. The read-only view must remain usable and must not write.
                    beginHeldWrite(path, "sess2") {
                        SqliteDurableStore.openReadOnly(path).use { other ->
                            assertEquals(1, checkNotNull(other.load("sess1")).entries.size)
                        }
                    }
                    assertEquals(1, checkNotNull(reader.load("sess1")).entries.size)

                    // Acquiring a lease would succeed on a writable connection, so this proves the view is read-only.
                    assertFailsWith<IllegalStateException> { reader.acquire("sess2", "reader-writer") }
                    assertFails { reader.commit(lease) { appendEntry(entry("rogue", "root")) } }
                    assertFails { reader.claimReceipt(lease, DurableReceipt("attempt", "c2", "sig", buildJsonObject { })) }
                    writer.commit(lease) { appendEntry(entry("child", "root")) }
                    assertEquals(1, checkNotNull(reader.load("sess1")).entries.size)
                    SqliteDurableStore.openReadOnly(path).use { newer ->
                        assertEquals(2, checkNotNull(newer.load("sess1")).entries.size)
                    }
                }

                // Closing the read-only view must not disturb the original writer.
                assertEquals(listOf("root", "child"), writer.load("sess1")!!.entries.map { it.requiredText("id") })
                lease.release()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun readOnlyOpenRejectsMissingFilesAndSymbolicLinks() = runTest {
        val dir = Files.createTempDirectory("autodev-sqlite-readonly-missing-")
        try {
            val missing = dir.resolve("nested/absent.sqlite")
            assertFailsWith<IllegalArgumentException> { SqliteDurableStore.openReadOnly(missing) }
            assertTrue(!Files.exists(missing) && !Files.exists(missing.parent))

            val real = dir.resolve("real.sqlite")
            SqliteDurableStore.open(real).use { it.acquire("sess1", "writer-a").release() }
            val link = dir.resolve("link.sqlite")
            Files.createSymbolicLink(link, real)
            assertFailsWith<IllegalArgumentException> { SqliteDurableStore.openReadOnly(link) }
            val dangling = dir.resolve("dangling.sqlite")
            Files.createSymbolicLink(dangling, dir.resolve("nowhere.sqlite"))
            assertFailsWith<IllegalArgumentException> { SqliteDurableStore.openReadOnly(dangling) }
            assertTrue(Files.exists(real) && !Files.exists(dir.resolve("nowhere.sqlite")))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun readOnlyAcquireAndCommitCannotWrite() = runTest {
        val dir = Files.createTempDirectory("autodev-sqlite-readonly-writes-")
        try {
            val path = dir.resolve("ro.sqlite")
            SqliteDurableStore.open(path).use { writer ->
                val lease = writer.acquire("sess1", "writer-a")
                writer.bind(lease, binding, header)
                SqliteDurableStore.openReadOnly(path).use { reader ->
                    assertFails { reader.acquire("sess1", "other") }
                    assertFails { reader.acquire("fresh", "other") }
                    assertFails { reader.commit(lease) { appendEntry(entry("rogue", null)) } }
                }
                assertEquals(listOf(), writer.load("sess1")!!.entries.map { it.requiredText("id") })
                assertNull(writer.load("fresh"))
                lease.release()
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
