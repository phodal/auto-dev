package cc.unitmesh.autodev.gateway

import cc.unitmesh.autodev.durable.*
import cc.unitmesh.autodev.storage.postgres.PostgresDurableStore
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.util.UUID
import kotlin.test.*

class InboxContractTest {
    private var now = 1_000L

    @Test fun memoryInboxUsesTheSameLeaseAndOrderingContract() = runBlocking {
        MemoryDurableStore { now }.use { verify(it, it) }
    }

    @Test fun twoSqliteConnectionsObserveTheSameHeadAndFencing() = runBlocking {
        val home = Files.createTempDirectory("inbox-")
        try {
            val db = home.resolve("state.sqlite")
            SqliteDurableStore.open(db) { now }.use { a ->
                SqliteDurableStore.open(db) { now }.use { b -> verify(a, b) }
            }
        } finally {
            home.toFile().deleteRecursively()
        }
    }

    @Test fun livePostgresOrdersConcurrentAdmissionWithoutStealingTheLease() = runBlocking {
        val url = System.getenv("AUTODEV_POSTGRES_URL").orEmpty()
        assumeTrue("Requires PostgreSQL", url.isNotBlank())
        PostgresDurableStore.open(url) { now }.use { a ->
            PostgresDurableStore.open(url) { now }.use { b -> verify(a, b) }
        }
    }

    private suspend fun verify(a: SessionInboxStore, b: SessionInboxStore) = coroutineScope {
        val id = "inbox-${UUID.randomUUID()}"
        val binding = DurableBinding("owner", id, "worker", "/workspace")
        val lease = a.acquire(id, "a", 100)
        a.bind(lease, binding, buildJsonObject { put("type", "session"); put("id", id) })
        val input = buildJsonObject { put("text", "hello") }
        val changed = buildJsonObject { put("text", "changed") }
        val initial = b.latestInboxPosition()
        val entries = List(12) { i -> async(Dispatchers.Default) {
            (if (i % 2 == 0) a else b).enqueue(binding, "first", input)
        } }.awaitAll()
        val first = entries.distinct().single()
        assertTrue(first.position > initial)
        assertTrue(b.latestInboxPosition() >= first.position)
        assertEquals(1L, a.cursor(id)?.seq)
        assertFailsWith<InboxConflict> { a.enqueue(binding, "first", changed) }
        assertFailsWith<IllegalArgumentException> { b.enqueue(binding.copy(target = "other"), "second", changed) }
        val second = b.enqueue(binding, "second", changed)
        assertTrue(second.position > first.position)
        assertTrue(a.latestInboxPosition() >= second.position)
        assertEquals(first, a.dueHead(lease))
        assertTrue(b.dueSessions(100).none { it.sessionId == id })
        assertTrue(lease.renew())
        val evidence = DocumentRef("proof", id, "test")
        assertFailsWith<IllegalStateException> {
            a.commit(lease) {
                putDocument(evidence, input)
                updateInbox(second.position, finished = true)
            }
        }
        assertNull(b.readDocument(id, evidence))
        assertFalse(b.inboxEntry(id, "second")!!.finished)
        a.commit(lease) { updateInbox(first.position, now + 200) }
        lease.release()
        assertTrue(b.dueSessions(100).none { it.sessionId == id })
        now += 200
        assertEquals(first.position, b.dueSessions(100).single { it.sessionId == id }.position)
        assertTrue(b.dueSessions(100, first.position).none { it.sessionId == id })
        val old = a.acquire(id, "a", 100)
        now += 100
        val next = b.acquire(id, "b", 100)
        assertFailsWith<IllegalStateException> { a.commit(old) { updateInbox(first.position, finished = true) } }
        b.commit(next) { putDocument(evidence, input); updateInbox(first.position, finished = true) }
        assertEquals(input, a.readDocument(id, evidence))
        assertTrue(a.enqueue(binding, "first", input).finished)
        assertEquals(second, b.dueHead(next))
        b.commit(next) { updateInbox(second.position) }
        next.release()
        a.enqueue(binding, "third", input)
        assertTrue(a.dueSessions(100).none { it.sessionId == id })
        assertNull(b.inboxEntry(id, "second")!!.dueAtMillis)
        assertFalse(b.inboxEntry(id, "second")!!.finished)
    }
}
