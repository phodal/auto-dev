package cc.unitmesh.autodev.gateway

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.host.*
import cc.unitmesh.autodev.host.jvm.supervisor.*
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readLine
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.nio.file.Files
import kotlin.test.*

class PersonalServerTest {
    private val spec = SessionSpec("main", "alice", "local-jvm", "/fixture", "v1", "model", "chat", 900_000)
    private val key = "owner".repeat(8)
    private val factory = HostFactory {
        val model = Model("fixture", "local", "test")
        HostCapabilities(model, ModelStream { _, _ -> Message.assistant(model, listOf(textBlock("reply"))) },
            emptyList(), Authorizer { Permission.Deny("No tools") })
    }

    @Test fun codesAreSingleUseBoundedAndRevocable() = runBlocking {
        var now = 100L
        val pairing = Pairing(key) { now }
        val old = pairing.issue()
        val next = pairing.issue()
        assertNull(pairing.redeem(old))
        now += 120_000
        assertNull(pairing.redeem(next))
        val exhausted = pairing.issue()
        repeat(5) { assertNull(pairing.redeem("incorrect")) }
        assertNull(pairing.redeem(exhausted))
        val code = pairing.issue().lowercase().replace("-", "")
        val one = (1..12).map { async(Dispatchers.Default) { pairing.redeem(code) } }.awaitAll().filterNotNull().single()
        val two = assertNotNull(pairing.redeem(pairing.issue()))
        assertNotEquals(one, two)
        assertFalse(pairing.valid(null))
        assertFalse(pairing.valid(one))
        assertTrue(pairing.valid("Bearer $one"))
        assertFalse(pairing.isOwner("Bearer $one"))
        pairing.logout("Bearer $one")
        assertFalse(pairing.valid("Bearer $one"))
        assertTrue(pairing.valid("Bearer $two"))
        now += 12 * 60 * 60_000L
        assertFalse(pairing.valid("Bearer $two"))
        assertTrue(pairing.valid("Bearer $key"))
    }

    @Test fun clientsSeeOnlyTheirBoundSessionsAndTheExactHeadIncludingWhileWaiting() = testApplication {
        val root = Files.createTempDirectory("personal-server")
        try {
            SqliteDurableStore.open(root.resolve("test.sqlite")).use { db ->
                val service = PersonalSessions(db, spec, factory, Pairing(key))
                service.initialize()
                val supervisor = service.supervisor
                supervisor.provision(spec.copy(sessionId = "hidden", principal = "bob"))
                application { personalGateway(service) }
                val sessions = "/v1/sessions"
                val path = "$sessions/main"
                suspend fun post(path: String, payload: String, token: String) = client.post(path) {
                    bearerAuth(token); contentType(ContentType.Application.Json); setBody(payload)
                }
                for (asset in listOf("/", "/app.css", "/app.js", "/app.webmanifest", "/icon.svg")) {
                    val response = client.get(asset)
                    assertEquals(HttpStatusCode.OK, response.status)
                    assertFalse(response.bodyAsText().contains(key))
                    assertContains(response.headers["Content-Security-Policy"].orEmpty(), "frame-ancestors 'none'")
                }
                assertEquals(HttpStatusCode.Unauthorized, client.get(sessions).status)
                assertEquals(HttpStatusCode.Unauthorized, client.get(path).status)
                assertEquals(HttpStatusCode.Unauthorized, client.post(sessions).status)
                assertEquals(HttpStatusCode.PayloadTooLarge, post("/v1/pair", "x".repeat(4097), "unused").status)
                val code = Json.parseToJsonElement(post("/v1/pair/code", "{}", key).bodyAsText()).jsonObject.string("code")!!
                val input = """{"code":"$code"}"""
                val device = Json.parseToJsonElement(post("/v1/pair", input, "unused").bodyAsText()).jsonObject.string("token")!!
                assertEquals(HttpStatusCode.Unauthorized, post("/v1/pair", input, "unused").status)
                assertEquals(HttpStatusCode.Unauthorized, post("/v1/pair/code", "{}", device).status)
                assertEquals(HttpStatusCode.NotFound, client.get("$sessions/hidden") { bearerAuth(device) }.status)
                assertEquals(HttpStatusCode.BadRequest, post(sessions, """{"id":"wrong","workspace":"/tmp"}""", device).status)
                assertEquals(HttpStatusCode.BadRequest, post(sessions, """{"id":"a/b"}""", device).status)
                for (id in listOf("_review", "review-", "_", "a".repeat(65))) {
                    assertEquals(HttpStatusCode.BadRequest, post(sessions, """{"id":"$id"}""", device).status)
                }
                assertEquals(HttpStatusCode.OK, post(sessions, """{"id":"test.01"}""", device).status)
                repeat(2) { assertEquals(HttpStatusCode.OK, post(sessions, """{"id":"project"}""", device).status) }
                assertEquals(HttpStatusCode.BadRequest, post(sessions, """{"id":"hidden"}""", device).status)
                val listing = client.get(sessions) { bearerAuth(device) }.bodyAsText()
                assertContains(listing, "project")
                assertFalse(listing.contains("hidden") || listing.contains("/fixture"))
                suspend fun fetch(tag: String? = null) = client.get(path) {
                    bearerAuth(device); tag?.let { header(HttpHeaders.IfNoneMatch, it) }
                }
                val initial = fetch()
                assertEquals("no-store", initial.headers[HttpHeaders.CacheControl])
                val tag = assertNotNull(initial.headers[HttpHeaders.ETag])
                assertEquals(HttpStatusCode.NotModified, fetch(tag).status)
                val text = "  first\n<code>  "
                supervisor.submit("main", "alice", "r1", text)
                supervisor.submit("main", "alice", "r2", "second")
                assertEquals(1, supervisor.drainOnce())
                val waiting = Json.parseToJsonElement(fetch(tag).bodyAsText()).jsonObject
                val summary = client.get(sessions) { bearerAuth(device) }.bodyAsText()
                assertContains(summary, "\"waiting\":true")
                assertFalse(summary.contains("first") || summary.contains("second"))
                assertEquals(1, waiting.getValue("queued").jsonPrimitive.int)
                assertEquals(text, waiting.getValue("current").jsonObject.string("text"))
                assertEquals("WAITING", waiting.getValue("current").jsonObject.string("status"))
                assertFalse(waiting.toString().contains("second"))
                assertNull(supervisor.describe("main", "bob", "r1"))
                assertEquals(HttpStatusCode.OK, post("$path/submissions/r1/decision", """{"id":"d","approved":true}""", device).status)
                supervisor.drainOnce()
                supervisor.drainOnce()
                val done = Json.parseToJsonElement(fetch().bodyAsText()).jsonObject
                assertEquals(listOf(text, "reply"), done.getValue("messages").jsonArray.map { it.jsonObject.string("text") })
                assertEquals("r2", done.getValue("current").jsonObject.string("requestId"))
                assertEquals(HttpStatusCode.NoContent, post("/v1/logout", "{}", device).status)
                assertEquals(HttpStatusCode.Unauthorized, fetch(tag).status)
                assertEquals(HttpStatusCode.OK, client.get(path) { bearerAuth(key) }.status)
            }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun revokedDeviceCannotReadTheNextWatchEvent() = testApplication {
        val root = Files.createTempDirectory("personal-watch")
        try {
            SqliteDurableStore.open(root.resolve("watch.sqlite")).use { db ->
                val pairing = Pairing(key)
                val service = PersonalSessions(db, spec, factory, pairing)
                service.initialize()
                application { personalGateway(service) }
                val device = assertNotNull(pairing.redeem(pairing.issue()))
                client.prepareGet("/v1/sessions/main/watch") { bearerAuth(device) }.execute { response ->
                    assertEquals(HttpStatusCode.OK, response.status)
                    val channel = response.bodyAsChannel()
                    withTimeout(5000) {
                        var received = false
                        while (true) {
                            val line = checkNotNull(channel.readLine())
                            if (line.isEmpty()) break
                            if (line.startsWith("data:")) received = true
                        }
                        assertTrue(received)
                        pairing.logout("Bearer $device")
                        service.supervisor.submit("main", "alice", "r1", "after logout")
                        assertNull(channel.readLine())
                    }
                }
            }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun interruptedCreationDoesNotBlockExistingSessionsOnRestart() = runBlocking<Unit> {
        val root = Files.createTempDirectory("personal-interrupted")
        try {
            val file = root.resolve("server.sqlite")
            SqliteDurableStore.open(file).use { db ->
                val service = PersonalSessions(db, spec, factory, Pairing(key))
                service.initialize()
                service.supervisor.submit("main", "alice", "original", "remember")
                // Stop after acquiring the new row, before binding it to a principal.
                db.acquire("new", "interrupted", 60_000).release()
                assertNull(db.cursor("new"))
            }
            SqliteDurableStore.open(file).use { db ->
                val service = PersonalSessions(db, spec, factory, Pairing(key))
                service.initialize()
                assertEquals("QUEUED", service.supervisor.status("main", "alice", "original")?.status)
                assertFalse(service.supervisor.owns("new", "alice"))
                service.create("new")
                assertTrue(service.supervisor.owns("new", "alice"))
                service.supervisor.provision(spec.copy(sessionId = "foreign", principal = "bob"))
                assertFailsWith<IllegalArgumentException> { service.initialize() }
            }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun restartingWithDifferentSettingsDoesNotDispatchOrChangeExistingWork() = runBlocking {
        val root = Files.createTempDirectory("personal-config")
        try {
            val file = root.resolve("server.sqlite")
            SqliteDurableStore.open(file).use { db ->
                val service = PersonalSessions(db, spec, factory, Pairing(key))
                service.initialize()
                service.create("other")
                service.supervisor.submit("other", "alice", "r1", "remember")
            }
            SqliteDurableStore.open(file).use { db ->
                for (changed in listOf(spec.copy(modelRef = "other"), spec.copy(workspaceVersion = "other"),
                    spec.copy(approvalTimeoutMillis = null), spec.copy(workspace = "/other"))) {
                    assertFailsWith<IllegalArgumentException> { PersonalSessions(db, changed, factory, Pairing(key)).initialize() }
                }
                val service = PersonalSessions(db, spec, factory, Pairing(key))
                service.initialize()
                assertEquals("QUEUED", service.supervisor.status("other", "alice", "r1")?.status)
            }
        } finally { root.toFile().deleteRecursively() }
    }
}
