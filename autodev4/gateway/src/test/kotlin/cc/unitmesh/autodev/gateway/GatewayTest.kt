package cc.unitmesh.autodev.gateway

import cc.unitmesh.autodev.durable.DurableBinding
import cc.unitmesh.autodev.durable.MemoryDurableStore
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GatewayTest {
    @Test fun concurrentWatchersSeeCommittedDeltas() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val binding = DurableBinding("owner", "sess1", "local", "/workspace")
        val header = buildJsonObject {
            put("type", "session")
            put("id", "sess1")
            put("version", 3)
            put("cwd", "/workspace")
        }
        val lease = store.acquire("sess1", "writer")
        store.bind(lease, binding, header)
        val view = StoreConversationView(store, "sess1")
        val before = view.snapshot()
        coroutineScope {
            val first = async { view.watch(before.seq).take(1).toList() }
            val second = async { view.watch(before.seq).take(1).toList() }
            store.commit(lease) {
                appendEntry(buildJsonObject {
                    put("type", "custom")
                    put("id", "root")
                    put("parentId", JsonNull)
                    put("customType", "note")
                })
                select("root")
            }
            assertEquals(1, first.await().size)
            assertEquals(1, second.await().size)
        }
        store.close()
    }

    @Test fun writerHandoffRejectsTheSecondOwnerUntilRelease() = testApplication {
        val store = MemoryDurableStore { 1_000 }
        application { gateway(store) }
        val first = client.post("/sessions/sess1/lease?owner=a&ttlMillis=30000")
        assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
        val conflict = client.post("/sessions/sess1/lease?owner=b&ttlMillis=30000")
        assertEquals(HttpStatusCode.Conflict, conflict.status)
        val snapshot = client.get("/sessions/sess1")
        assertEquals(HttpStatusCode.OK, snapshot.status)
        assertTrue(snapshot.bodyAsText().contains("sess1"))
        store.close()
    }

    @Test fun takeoverResumesUnfinishedTasksAndReleasesTheLease() = testApplication {
        val store = MemoryDurableStore { 1_000 }
        val binding = DurableBinding("owner", "sess1", "local", "/workspace")
        val header = buildJsonObject {
            put("type", "session")
            put("id", "sess1")
            put("version", 3)
            put("cwd", "/workspace")
        }
        val lease = store.acquire("sess1", "writer")
        store.bind(lease, binding, header)
        store.commit(lease) {
            putTask(
                cc.unitmesh.autodev.durable.TaskRecord(
                    id = "tool-1",
                    sessionId = "sess1",
                    kind = cc.unitmesh.autodev.durable.TaskKind.TOOL_CALL,
                    replay = cc.unitmesh.autodev.durable.ReplayPolicy.AT_MOST_ONCE,
                    checkpoint = buildJsonObject { put("call", "c1") },
                    status = cc.unitmesh.autodev.durable.TaskStatus.RUNNING,
                )
            )
        }
        lease.release()
        application { gateway(store) }
        val takeover = client.post("/sessions/sess1/takeover?owner=node-b")
        assertEquals(HttpStatusCode.OK, takeover.status, takeover.bodyAsText())
        assertEquals(0, store.unfinishedTasks("sess1").size)
        val next = client.post("/sessions/sess1/lease?owner=node-c&ttlMillis=30000")
        assertEquals(HttpStatusCode.OK, next.status, next.bodyAsText())
        store.close()
    }

    @Test fun lateJoinSnapshotIncludesCommittedEntries() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val binding = DurableBinding("owner", "sess1", "local", "/workspace")
        val header = buildJsonObject {
            put("type", "session")
            put("id", "sess1")
            put("version", 3)
            put("cwd", "/workspace")
        }
        val lease = store.acquire("sess1", "writer")
        store.bind(lease, binding, header)
        store.commit(lease) {
            appendEntry(buildJsonObject {
                put("type", "custom")
                put("id", "root")
                put("parentId", JsonNull)
                put("customType", "note")
            })
            select("root")
        }
        val view = StoreConversationView(store, "sess1")
        val snapshot = view.snapshot()
        assertTrue(snapshot.seq > 0)
        assertTrue(snapshot.view.toString().contains("root"))
        val replay = view.watch(0).take(1).toList()
        assertEquals(snapshot.seq, replay.single().seq)
        store.close()
    }
}
