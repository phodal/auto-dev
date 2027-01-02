package cc.unitmesh.autodev.gateway

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.durable.*
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.DurableRuntime
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionHost
import cc.unitmesh.autodev.host.Permission
import cc.unitmesh.autodev.host.jvm.DurableSession
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import kotlin.test.*

class GatewayBoundaryTest {
    private val binding = ExecutionBinding("owner", "s1", "local", "/workspace")
    private val model = Model("fixture", "local", "test")
    private val takeover = "/sessions/s1/takeover?owner=runner-b"

    private fun open(store: MemoryDurableStore) = DurableSession.open(store, binding, owner = "runner-a")

    private fun DurableSession.host(stream: ModelStream) = ExecutionHost(
        binding, manager, model, stream, emptyList(), Authorizer { Permission.Allow },
        receipts = receipts, durable = DurableRuntime(store, lease),
    )

    private fun stale(attempt: String) = TaskRecord(
        "stale-model", "s1", TaskKind.MODEL_REQUEST, ownerTaskId = attempt,
        replay = ReplayPolicy.SAFE, checkpoint = buildJsonObject { put("attempt", attempt) },
        status = TaskStatus.REQUESTED,
    )

    private suspend fun HttpClient.submit() = post("/sessions/s1/submit") {
        contentType(ContentType.Application.Json)
        setBody("""{"text":"hello","requestId":"request-1"}""")
    }

    @Test fun takeoverWithoutHostOnlyReconciles() = testApplication {
        MemoryDurableStore().use { store ->
            open(store).use { opened ->
                store.commit(opened.lease) {
                    putTask(TaskRecord(
                        "turn", "s1", TaskKind.EXTENSION, replay = ReplayPolicy.SAFE,
                        checkpoint = buildJsonObject { put("attempt", "turn") }, status = TaskStatus.RUNNING,
                    ))
                }
            }
            application { gateway(store) }
            assertEquals(HttpStatusCode.OK, client.post(takeover).status)
            assertEquals(TaskStatus.REQUESTED, store.lookupTask("s1", "turn")?.status)
            assertEquals(HttpStatusCode.OK, client.get("/sessions/s1").status)
            assertEquals(HttpStatusCode.NotFound, client.get("/sessions/s1/attempt").status)
            val submit = client.submit()
            assertEquals(HttpStatusCode.NotFound, submit.status)
            assertEquals("session is not hosted", submit.bodyAsText())
            assertEquals(TaskStatus.REQUESTED, store.lookupTask("s1", "turn")?.status)
            store.acquire("s1", "runner-c").release()
        }
    }

    @Test fun synchronousSubmitBlocksAfterAcceptanceAndRejectsPendingDuplicate() = testApplication {
        MemoryDurableStore().use { store ->
            open(store).use { opened ->
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val host = opened.host(ModelStream { _, _ ->
                    entered.complete(Unit)
                    release.await()
                    Message.assistant(model, listOf(textBlock("ok")))
                })
                try {
                    val sessions = GatewaySessions().apply { register(host) }
                    application { gateway(store, sessions) }
                    coroutineScope {
                        val response = async { client.submit() }
                        try {
                            withTimeout(10_000) { entered.await() }
                            val accepted = assertNotNull(store.findSubmission("s1", "request-1"))
                            assertEquals("pending", accepted.getValue("status").jsonPrimitive.content)
                            assertTrue(accepted.getValue("attemptId").jsonPrimitive.content.isNotBlank())
                            assertFalse(response.isCompleted)
                            assertEquals(HttpStatusCode.Conflict, withTimeout(10_000) { client.submit() }.status)
                        } finally {
                            release.complete(Unit)
                        }
                        assertEquals(HttpStatusCode.OK, withTimeout(10_000) { response.await() }.status)
                        val finished = assertNotNull(store.findSubmission("s1", "request-1"))
                        assertEquals("completed", finished.getValue("status").jsonPrimitive.content)
                    }
                } finally {
                    host.close()
                }
            }
        }
    }

    @Test fun completedTurnWithAnOrphanDoesNotResumeOrTouchOtherTasks() = testApplication {
        MemoryDurableStore().use { store ->
            open(store).use { opened ->
                var calls = 0
                val host = opened.host(ModelStream { _, _ ->
                    calls++
                    Message.assistant(model, listOf(textBlock("ok")))
                })
                try {
                    val attempt = host.prompt("hello", "request-1").attempt.id
                    assertTrue(store.unfinishedTasks("s1").isEmpty())
                    val sessions = GatewaySessions().apply { register(host) }
                    application { gateway(store, sessions) }
                    assertEquals(HttpStatusCode.OK, client.post(takeover).status)
                    val obsolete = stale(attempt)
                    val retained = listOf(
                        obsolete.copy(id = "other", ownerTaskId = "another-turn"),
                        obsolete.copy(id = "background", background = true),
                        obsolete.copy(id = "tool", kind = TaskKind.TOOL_CALL),
                        obsolete.copy(id = "running", status = TaskStatus.RUNNING),
                        obsolete.copy(id = "unsafe", replay = ReplayPolicy.AT_MOST_ONCE),
                    )
                    val journal = store.readEntries("s1")
                    val submitted = store.findSubmission("s1", "request-1")
                    store.commit(opened.lease) {
                        // Legacy attempts had no reverse request id in their checkpoint.
                        putTask(checkNotNull(task(attempt)).copy(checkpoint = buildJsonObject { put("attempt", attempt) }))
                        putTask(obsolete)
                        retained.forEach(::putTask)
                    }
                    repeat(2) { assertEquals(HttpStatusCode.OK, client.post(takeover).status) }
                    assertEquals(1, calls)
                    assertEquals(journal, store.readEntries("s1"))
                    assertEquals(submitted, store.findSubmission("s1", "request-1"))
                    assertEquals(TaskStatus.INTERRUPTED, store.lookupTask("s1", obsolete.id)?.status)
                    assertEquals(retained.toSet(), store.unfinishedTasks("s1").toSet())
                } finally {
                    host.close()
                }
            }
        }
    }

    @Test fun pendingWithoutAnyTaskIsDeliveredEvenWithACompletedPreviousTurn() = testApplication {
        MemoryDurableStore().use { store ->
            open(store).use { opened ->
                var calls = 0
                val host = opened.host(ModelStream { request, _ ->
                    calls++
                    Message.assistant(model, listOf(textBlock(request.messages.last().text)))
                })
                try {
                    host.prompt("first", "first")
                    val pending = buildJsonObject {
                        put("requestId", "other-id")
                        put("attemptId", "reserved-attempt")
                        put("status", "pending")
                        put("text", "second")
                        put("leafId", host.leafId)
                    }
                    store.commit(opened.lease) {
                        recordSubmission("other-id", pending)
                        putDocument(DocumentRef("active-prompt", "s1", "current"), pending)
                    }
                    application { gateway(store, GatewaySessions().apply { register(host) }) }
                    repeat(2) { assertEquals(HttpStatusCode.OK, client.post(takeover).status) }
                    assertEquals(2, calls)
                    assertEquals("reserved-attempt", host.prompt("second", "other-id").attempt.id)
                    assertEquals(2, calls)
                } finally {
                    host.close()
                }
            }
        }
    }
}
