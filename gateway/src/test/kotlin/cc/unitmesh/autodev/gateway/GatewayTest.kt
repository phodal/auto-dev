package cc.unitmesh.autodev.gateway

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.ToolCall
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.durable.DurableBinding
import cc.unitmesh.autodev.durable.DurableTaskCoordinator
import cc.unitmesh.autodev.durable.MemoryDurableStore
import cc.unitmesh.autodev.durable.StoreTaskRunner
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.DurableRuntime
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionHost
import cc.unitmesh.autodev.host.Permission
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

    @Test fun takeoverUsesTheInjectedCoordinatorFactory() = testApplication {
        val store = MemoryDurableStore { 1_000 }
        val binding = DurableBinding("owner", "sess-factory", "local", "/workspace")
        val header = buildJsonObject {
            put("type", "session")
            put("id", "sess-factory")
            put("version", 3)
            put("cwd", "/workspace")
        }
        val lease = store.acquire("sess-factory", "writer")
        store.bind(lease, binding, header)
        store.commit(lease) {
            putTask(
                cc.unitmesh.autodev.durable.TaskRecord(
                    id = "factory-task",
                    sessionId = "sess-factory",
                    kind = cc.unitmesh.autodev.durable.TaskKind.TOOL_CALL,
                    replay = cc.unitmesh.autodev.durable.ReplayPolicy.SAFE,
                    checkpoint = buildJsonObject { put("call", "c1") },
                    status = cc.unitmesh.autodev.durable.TaskStatus.RUNNING,
                ),
            )
        }
        lease.release()
        var calls = 0
        application {
            gateway(store, coordinatorFactory = { durableStore ->
                object : DurableTaskCoordinator by StoreTaskRunner(durableStore) {
                    override suspend fun resumeUnfinished(lease: cc.unitmesh.autodev.durable.SessionLease) {
                        calls += 1
                    }
                }
            })
        }

        val takeover = client.post("/sessions/sess-factory/takeover?owner=node-b")
        assertEquals(HttpStatusCode.OK, takeover.status, takeover.bodyAsText())
        assertEquals(1, calls)
        assertEquals(1, store.unfinishedTasks("sess-factory").size)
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

    @Test fun watchAfterSeqSkipsAlreadySeenEntries() = runTest {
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
        val first = view.snapshot()
        store.commit(lease) {
            appendEntry(buildJsonObject {
                put("type", "custom")
                put("id", "next")
                put("parentId", "root")
                put("customType", "note")
            })
            select("next")
        }
        val delta = view.watch(first.seq).take(1).toList().single()
        assertTrue(delta.seq > first.seq)
        assertTrue(delta.ops.toString().contains("next"))
        assertTrue(delta.ops.none { it.toString().contains("\"root\"") && !it.toString().contains("next") })
        store.close()
    }

    @Test fun reconnectRepairsSelectionEvenWithoutANewJournalEntry() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire("s", "writer")
        val manager = SessionManager.inMemory("/workspace", "s")
        store.bind(lease, DurableBinding("owner", "s", "local", "/workspace"), manager.header)
        val root = manager.appendMessage(Message.user("root").fields)
        val tip = manager.appendMessage(Message.user("tip").fields)
        store.commit(lease) { manager.getEntries().forEach { appendEntry(it) }; select(tip) }
        val view = StoreConversationView(store, "s")
        val seen = view.snapshot()
        store.commit(lease) { select(root) }
        val repair = withTimeout(1_000) { view.watch(seen.seq).take(1).toList().single() }
        assertEquals(seen.seq, repair.seq)
        assertEquals("selection", repair.ops.single()["type"].toString().trim('"'))
        assertEquals(root, repair.ops.single()["leafId"].toString().trim('"'))
        store.close()
    }

    @Test fun lastEventIdRepairsSelectionAndReplaysOnlyUnseenEntries() = testApplication {
        val store = MemoryDurableStore { 1_000 }
        val lease = store.acquire("reconnect", "writer")
        val manager = SessionManager.inMemory("/workspace", "reconnect")
        store.bind(lease, DurableBinding("owner", "reconnect", "local", "/workspace"), manager.header)
        val root = manager.appendMessage(Message.user("root").fields)
        val tip = manager.appendMessage(Message.user("tip").fields)
        store.commit(lease) { manager.getEntries().forEach { appendEntry(it) }; select(tip) }
        val view = StoreConversationView(store, "reconnect")
        val snapshot = view.snapshot()
        application { gateway(store) }
        store.commit(lease) { select(root) }
        val next = view.snapshot()
        assertEquals(snapshot.seq, next.seq)
        assertTrue(next.revision > snapshot.revision)
        client.prepareGet("/sessions/reconnect/watch?afterSeq=0") {
            header("Last-Event-ID", "${snapshot.seq}:${snapshot.revision}")
        }.execute { response ->
            val data = nextSseData(response.bodyAsChannel())
            assertTrue(data.contains(root), data)
            assertTrue(data.contains("\"revision\":${next.revision}"), data)
            assertFalse(data.contains("\"entry\""), data)
        }
        // A legacy event id carries only the journal position, so selection must be reasserted.
        client.prepareGet("/sessions/reconnect/watch") {
            header("Last-Event-ID", snapshot.seq.toString())
        }.execute { response ->
            val data = nextSseData(response.bodyAsChannel())
            assertTrue(data.contains(root), data)
            assertFalse(data.contains("\"entry\""), data)
        }
        val extra = manager.appendMessage(Message.user("unseen").fields)
        store.commit(lease) { appendEntry(manager.getEntries().last()); select(extra) }
        client.prepareGet("/sessions/reconnect/watch?afterSeq=${next.seq}&afterRevision=${next.revision}").execute { response ->
            val delta = nextSseData(response.bodyAsChannel())
            assertTrue(delta.contains("unseen"), delta)
            assertFalse(delta.contains("\"text\":\"root\""), delta)
        }
        client.prepareGet("/sessions/reconnect/watch?afterSeq=9999").execute { response ->
            assertTrue(nextSseData(response.bodyAsChannel()).contains("\"entries\""))
        }
        store.close()
    }

    @Test fun hostedTakeoverResumesAnInterruptedTurn() = testApplication {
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
        val model = Model("fixture", "local", "test")
        val manager = SessionManager.inMemory("/workspace", "sess1")
        manager.attachJournal(
            select = { leaf ->
                kotlinx.coroutines.runBlocking { store.commit(lease) { select(leaf) } }
            },
            write = { entry ->
                kotlinx.coroutines.runBlocking {
                    store.commit(lease) {
                        appendEntry(entry)
                        select(entry["id"].toString().trim('"'))
                    }
                }
            },
        )
        manager.appendMessage(Message.user("edit").fields)
        manager.appendMessage(
            Message.assistant(
                model,
                listOf(ToolCall("call-1", "change", buildJsonObject { put("target", "note") }).fields),
                StopReason.TOOL_USE,
            ).fields,
        )
        val host = ExecutionHost(
            ExecutionBinding("owner", "sess1", "local", "/workspace"),
            manager, model, ModelStream { _, _ -> Message.assistant(model, listOf(textBlock("recovered"))) },
            emptyList(), Authorizer { Permission.Allow },
            durable = DurableRuntime(store, lease),
        )
        val sessions = GatewaySessions()
        sessions.register(host)
        application { gateway(store, sessions) }
        val takeover = client.post("/sessions/sess1/takeover?owner=node-b")
        assertEquals(HttpStatusCode.OK, takeover.status, takeover.bodyAsText())
        assertTrue(takeover.bodyAsText().contains("attemptId"))
        assertFalse(takeover.bodyAsText().contains("node-b"))
        assertTrue(manager.getEntries().any { it.toString().contains("interrupted") })
        host.close()
        store.close()
    }

    @Test fun lateJoinWatchSendsSnapshotThenDeltaAndReconnectsFromAfterSeq() = testApplication {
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
        application { gateway(store) }
        val snapshotSeq = StoreConversationView(store, "sess1").snapshot().seq
        client.prepareGet("/sessions/sess1/watch").execute { response ->
            val channel = response.bodyAsChannel()
            val snapshot = nextSseData(channel)
            assertTrue(snapshot.contains("root"), snapshot)
            assertTrue(snapshot.contains("\"seq\""), snapshot)
            store.commit(lease) {
                appendEntry(buildJsonObject {
                    put("type", "custom")
                    put("id", "next")
                    put("parentId", "root")
                    put("customType", "note")
                })
                select("next")
            }
            val delta = nextSseData(channel)
            assertTrue(delta.contains("next"), delta)
        }
        client.prepareGet("/sessions/sess1/watch?afterSeq=$snapshotSeq").execute { response ->
            val delta = nextSseData(response.bodyAsChannel())
            assertTrue(delta.contains("next"), delta)
            assertFalse(delta.contains("\"entries\""), delta)
        }
        store.close()
    }

    @Test fun steerAndFollowUpRejectAMismatchedAttempt() = testApplication {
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
        val release = CompletableDeferred<Unit>()
        val model = Model("fixture", "local", "test")
        val manager = SessionManager.inMemory("/workspace", "sess1")
        manager.attachJournal(
            select = { leaf -> kotlinx.coroutines.runBlocking { store.commit(lease) { select(leaf) } } },
            write = { entry ->
                kotlinx.coroutines.runBlocking {
                    store.commit(lease) {
                        appendEntry(entry)
                        select(entry["id"].toString().trim('"'))
                    }
                }
            },
        )
        val host = ExecutionHost(
            ExecutionBinding("owner", "sess1", "local", "/workspace"),
            manager, model, ModelStream { _, _ ->
                release.await()
                Message.assistant(model, listOf(textBlock("done")))
            },
            emptyList(), Authorizer { Permission.Allow },
            durable = DurableRuntime(store, lease),
        )
        val sessions = GatewaySessions()
        sessions.register(host)
        application { gateway(store, sessions) }
        coroutineScope {
            val run = async { host.prompt("hello") }
            val attemptId = withTimeout(5_000) {
                while (true) {
                    val current = client.get("/sessions/sess1/attempt").bodyAsText()
                    val id = Regex("\"attemptId\"\\s*:\\s*\"([^\"]+)\"").find(current)?.groupValues?.get(1)
                    if (!id.isNullOrBlank()) return@withTimeout id
                    delay(20)
                }
                error("unreachable")
            }
            val mismatch = client.post("/sessions/sess1/steer") {
                contentType(ContentType.Application.Json)
                setBody("""{"attemptId":"stale","text":"nope"}""")
            }
            assertEquals(HttpStatusCode.Conflict, mismatch.status, mismatch.bodyAsText())
            val steered = client.post("/sessions/sess1/steer") {
                contentType(ContentType.Application.Json)
                setBody("""{"attemptId":"$attemptId","text":"steer"}""")
            }
            assertEquals(HttpStatusCode.OK, steered.status, steered.bodyAsText())
            val followed = client.post("/sessions/sess1/followUp") {
                contentType(ContentType.Application.Json)
                setBody("""{"attemptId":"$attemptId","text":"later"}""")
            }
            assertEquals(HttpStatusCode.OK, followed.status, followed.bodyAsText())
            release.complete(Unit)
            run.await()
        }
        host.close()
        store.close()
    }

    @Test fun submitIsIdempotentForTheSameRequestId() = testApplication {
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
        val manager = SessionManager.inMemory("/workspace", "sess1")
        manager.attachJournal(
            select = { leaf -> kotlinx.coroutines.runBlocking { store.commit(lease) { select(leaf) } } },
            write = { entry ->
                kotlinx.coroutines.runBlocking {
                    store.commit(lease) {
                        appendEntry(entry)
                        select(entry["id"].toString().trim('"'))
                    }
                }
            },
        )
        var calls = 0
        val model = Model("fixture", "local", "test")
        val host = ExecutionHost(
            ExecutionBinding("owner", "sess1", "local", "/workspace"),
            manager, model, ModelStream { _, _ ->
                calls++
                Message.assistant(model, listOf(textBlock("once")))
            },
            emptyList(), Authorizer { Permission.Allow },
            durable = DurableRuntime(store, lease),
        )
        val sessions = GatewaySessions()
        sessions.register(host)
        application { gateway(store, sessions) }
        val first = client.post("/sessions/sess1/submit") {
            contentType(ContentType.Application.Json)
            setBody("""{"text":"hello","requestId":"req-1"}""")
        }
        assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
        val second = client.post("/sessions/sess1/submit") {
            contentType(ContentType.Application.Json)
            setBody("""{"text":"hello","requestId":"req-1"}""")
        }
        assertEquals(HttpStatusCode.OK, second.status, second.bodyAsText())
        assertEquals(first.bodyAsText(), second.bodyAsText())
        val conflict = client.post("/sessions/sess1/submit") {
            contentType(ContentType.Application.Json)
            setBody("""{"text":"different","requestId":"req-1"}""")
        }
        assertEquals(HttpStatusCode.Conflict, conflict.status)
        assertEquals(1, calls)
        host.close()
        store.close()
    }
}

private suspend fun nextSseData(channel: io.ktor.utils.io.ByteReadChannel): String = withTimeout(5_000) {
    while (true) {
        val line = channel.readUTF8Line() ?: error("watch stream closed")
        if (line.startsWith("data:")) return@withTimeout line.removePrefix("data:").trim()
    }
    error("unreachable")
}
