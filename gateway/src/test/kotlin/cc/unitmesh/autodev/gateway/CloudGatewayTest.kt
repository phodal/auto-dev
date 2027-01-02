package cc.unitmesh.autodev.gateway

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.durable.MemoryDurableStore
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.Permission
import cc.unitmesh.autodev.host.jvm.supervisor.*
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.test.*

class CloudGatewayTest {
    private val spec = SessionSpec("demo", "alice", "worker-a", "/workspace", "rev-1", "local", "read-only")
    private val model = Model("fixture", "local", "test")
    private val base = "/v1/sessions/demo/submissions"
    private fun supervisor(store: MemoryDurableStore, stream: ModelStream) = SessionSupervisor(store, HostFactory { current ->
        assertEquals(spec.copy(approvalTimeoutMillis = current.approvalTimeoutMillis), current)
        HostCapabilities(model, stream, emptyList(), Authorizer { Permission.Allow })
    })

    private suspend fun HttpClient.submit(request: String = "r1", text: String = "hello", actor: String = "alice") = post(base) {
        header(HttpHeaders.Authorization, actor)
        contentType(ContentType.Application.Json)
        setBody("""{"requestId":"$request","text":"$text"}""")
    }

    private suspend fun HttpClient.query(request: String = "r1") = get("$base/$request") {
        header(HttpHeaders.Authorization, "alice")
    }.let { response ->
        assertEquals(HttpStatusCode.OK, response.status)
        Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    @Test fun enqueueIsIndependentOfHostAndRunningDuplicatesKeepTheirHandle() = testApplication {
        MemoryDurableStore().use { store ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val prompts = mutableListOf<String>()
            val service = supervisor(store, ModelStream { request, _ ->
                prompts += request.messages.last().text
                entered.complete(Unit)
                release.await()
                Message.assistant(model, listOf(textBlock("done-${prompts.size}")))
            })
            service.provision(spec)
            application { cloudGateway(service) { it.request.headers[HttpHeaders.Authorization] } }
            val receipt = client.submit()
            assertEquals(HttpStatusCode.Accepted, receipt.status, receipt.bodyAsText())
            assertEquals("$base/r1", receipt.headers[HttpHeaders.Location])
            assertEquals("QUEUED", client.query().string("status"))
            assertTrue(store.readEntries("demo").isEmpty())
            coroutineScope {
                val started = async(Dispatchers.Default) { service.drainOnce() }
                try {
                    withTimeout(10_000) { entered.await() }
                    assertEquals("RUNNING", client.query().string("status"))
                    assertEquals(HttpStatusCode.Accepted, client.submit().status)
                    assertEquals(HttpStatusCode.Conflict, client.submit(text = "changed").status)
                    assertEquals(HttpStatusCode.Accepted, client.submit("r2", "second").status)
                    assertEquals(0, service.drainOnce())
                } finally { release.complete(Unit) }
                assertEquals(1, started.await())
            }
            val archived = client.query()
            assertEquals("COMPLETED", archived.string("status"))
            assertEquals("done-1", archived.string("answer"))
            assertNotNull(archived.string("attemptId"))
            assertEquals(1, service.drainOnce())
            assertEquals("done-2", client.query("r2").string("answer"))
            assertEquals(listOf("hello", "second"), prompts)
            val before = store.cursor("demo")
            assertEquals(HttpStatusCode.Accepted, client.submit().status)
            assertEquals(archived, client.query())
            assertEquals(0, service.drainOnce())
            assertEquals(before, store.cursor("demo"))
        }
    }

    @Test fun accessIsCheckedBeforeEveryReadWriteAndWatchAndTargetsCannotBeOverridden() = testApplication {
        MemoryDurableStore().use { store ->
            val service = supervisor(store, ModelStream { _, _ -> error("unexpected dispatch") })
            service.provision(spec)
            application { cloudGateway(service) { it.request.headers[HttpHeaders.Authorization] } }
            val before = store.cursor("demo")
            for (path in listOf("$base/r1", "/sessions/demo/watch", "/v1/sessions/demo/watch")) {
                assertEquals(HttpStatusCode.Unauthorized, client.get(path).status)
                assertEquals(HttpStatusCode.NotFound, client.get(path) { header(HttpHeaders.Authorization, "bob") }.status)
            }
            assertEquals(HttpStatusCode.NotFound, client.submit(actor = "bob").status)
            assertEquals(HttpStatusCode.BadRequest, client.post(base) {
                header(HttpHeaders.Authorization, "alice")
                contentType(ContentType.Application.Json)
                setBody("""{"requestId":"r1","text":"hi","target":"other"}""")
            }.status)
            assertEquals(HttpStatusCode.BadRequest, client.submit("../bad").status)
            assertEquals(HttpStatusCode.NotFound, client.post("/sessions/demo/takeover?owner=x").status)
            assertEquals(HttpStatusCode.NotFound, client.post("/sessions/demo/lease?owner=x").status)
            assertTrue(store.dueSessions(20).isEmpty())
            assertEquals(before, store.cursor("demo"))
        }
    }

    @Test fun localRoutesDoNotReadOrReconcileSupervisedSessions() = testApplication {
        MemoryDurableStore().use { store ->
            val service = supervisor(store, ModelStream { _, _ -> error("unexpected dispatch") })
            service.provision(spec)
            application { gateway(store) }
            val before = store.cursor("demo")
            assertEquals(HttpStatusCode.NotFound, client.get("/sessions/demo").status)
            assertEquals(HttpStatusCode.NotFound, client.get("/sessions/demo/watch").status)
            assertEquals(HttpStatusCode.NotFound, client.post("/sessions/demo/takeover?owner=x").status)
            assertEquals(HttpStatusCode.NotFound, client.post("/sessions/demo/lease?owner=x").status)
            assertEquals(before, store.cursor("demo"))
            store.acquire("demo", "verifier").release()
        }
    }

    @Test fun approvalReleasesLeaseAndDuplicatesAreReadOnly() = testApplication {
        var now = 1_000L
        MemoryDurableStore { now }.use { store ->
            var calls = 0
            val service = supervisor(store, ModelStream { _, _ ->
                calls++
                Message.assistant(model, listOf(textBlock("ok")))
            })
            service.provision(spec.copy(approvalTimeoutMillis = 100))
            application { cloudGateway(service) { it.request.headers[HttpHeaders.Authorization] } }
            suspend fun decide(request: String, allow: Boolean) = client.post("$base/$request/decision") {
                header(HttpHeaders.Authorization, "alice")
                contentType(ContentType.Application.Json)
                setBody("""{"id":"decision-1","approved":$allow}""")
            }
            for (r in listOf("r1", "r2", "r3")) assertEquals(HttpStatusCode.Accepted, client.submit(r).status)
            assertEquals(1, service.drainOnce())
            assertEquals("WAITING", client.query().string("status"))
            assertEquals(1_100L, client.query().getValue("untilMillis").jsonPrimitive.long)
            assertEquals(0, service.drainOnce())
            store.acquire("demo", "another-process").release()
            assertEquals(HttpStatusCode.Conflict, decide("r2", true).status)
            assertEquals(HttpStatusCode.OK, decide("r1", true).status)
            assertEquals(HttpStatusCode.OK, decide("r1", true).status)
            assertEquals(HttpStatusCode.Conflict, decide("r1", false).status)
            assertEquals(1, service.drainOnce())
            assertEquals("COMPLETED", client.query().string("status"))
            assertEquals(1, service.drainOnce())
            assertEquals(HttpStatusCode.OK, decide("r2", false).status)
            assertEquals("DENIED", client.query("r2").string("status"))
            assertEquals(1, service.drainOnce())
            now = 1_100
            assertEquals(HttpStatusCode.Conflict, decide("r3", true).status)
            assertEquals("TIMED_OUT", client.query("r3").string("status"))
            assertEquals(0, service.drainOnce())
            assertEquals(1, calls)
        }
    }
}
