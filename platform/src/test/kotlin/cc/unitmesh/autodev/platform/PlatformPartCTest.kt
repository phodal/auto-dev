package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlatformPartCTest {
    @Test fun egressRejectsSsrfAllowlistMissRedirectLeakAndRedactsSecrets() {
        val allowed = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val other = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val leaked = AtomicReference<String?>(null)
        allowed.createContext("/ok") { exchange ->
            val auth = exchange.requestHeaders.getFirst("Authorization").orEmpty()
            val body = "token=$auth"
            exchange.sendResponseHeaders(200, body.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        allowed.createContext("/redirect") { exchange ->
            exchange.responseHeaders.add("Location", "http://localhost:${other.address.port}/capture")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        other.createContext("/capture") { exchange ->
            leaked.set(exchange.requestHeaders.getFirst("Authorization"))
            val body = "captured"
            exchange.sendResponseHeaders(200, body.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        allowed.start()
        other.start()
        try {
            withRuntime("part-c-egress", allowPrivate = true) { fixture ->
                val secret = fixture.service.createSecret(
                    fixture.owner, "api", "super-secret-token", allowedHosts = listOf("127.0.0.1"),
                )
                fixture.service.grant(fixture.owner, "secret", secret.str("id")!!, fixture.project)
                val agent = launchAgent(fixture, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{}}}""")
                val record = fixture.store.get("agent", agent)!!
                val placeholder = placeholder(secret.str("id")!!)
                val fetched = runBlocking {
                    fixture.runtime.fetchForAgent(
                        record, "http://127.0.0.1:${allowed.address.port}/ok",
                        mapOf("Authorization" to "Bearer $placeholder"),
                    )
                }
                assertTrue(fetched.second.contains("[redacted]"), fetched.second)
                assertFalse(fetched.second.contains("super-secret-token"), fetched.second)
                fixture.runtime.event(fixture.project, agent, "tool", jsonOf("text" to "got super-secret-token"))
                val events = fixture.store.events(agent).joinToString { it.second.toString() }
                assertFalse(events.contains("super-secret-token"), events)

                val redirected = runBlocking {
                    fixture.runtime.fetchForAgent(
                        record, "http://127.0.0.1:${allowed.address.port}/redirect",
                        mapOf("Authorization" to "Bearer $placeholder"),
                    )
                }
                assertTrue(redirected.second.contains("captured"), redirected.second)
                assertTrue(leaked.get().isNullOrBlank(), leaked.get())

                val denied = assertFailsWith<PlatformException> {
                    runBlocking {
                        fixture.runtime.fetchForAgent(
                            record, "http://example.com/secret",
                            mapOf("Authorization" to "Bearer $placeholder"),
                        )
                    }
                }
                assertEquals(403, denied.status)
            }
            withRuntime("part-c-ssrf", allowPrivate = false) { fixture ->
                val agent = launchAgent(fixture, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{}}}""")
                val record = fixture.store.get("agent", agent)!!
                val blocked = assertFailsWith<IllegalArgumentException> {
                    runBlocking { fixture.runtime.fetchForAgent(record, "http://127.0.0.1:${allowed.address.port}/ok") }
                }
                assertTrue(blocked.message!!.contains("Private") || blocked.message!!.contains("blocked"))
            }
        } finally {
            allowed.stop(0)
            other.stop(0)
        }
    }

    @Test fun spawnDepthConcurrencyTimeoutAclAndBudgetBreakers() {
        withRuntime("part-c-spawn", hang = true) { fixture ->
            val config = fixture.service.createConfig(
                fixture.owner, fixture.project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"subagents":{"fork":{"type":"self"},"concurrency":4,"timeout_ms":300000}}""",
                "json",
            )
            val compiled = compileAgentConfig(parseConfigSource(config.str("source")!!, "json"))
            val parent = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "") }
            val parentRecord = fixture.store.get("agent", parent.str("id")!!)!!
            val children = (1..4).map { index ->
                runBlocking { fixture.runtime.spawn(parentRecord, compiled, "fork", "child-$index") }
            }
            val limited = assertFailsWith<PlatformException> {
                runBlocking { fixture.runtime.spawn(parentRecord, compiled, "fork", "child-5") }
            }
            assertEquals(429, limited.status)

            val childRecord = fixture.store.get("agent", children.first())!!
            val nested = assertFailsWith<PlatformException> {
                runBlocking { fixture.runtime.spawn(childRecord, compiled, "fork", "grandchild") }
            }
            assertEquals(403, nested.status)

            val peer = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "") }
            val peerDenied = assertFailsWith<PlatformException> {
                runBlocking { fixture.runtime.readAgent(parentRecord, peer.str("id")!!) }
            }
            assertEquals(403, peerDenied.status)
            fixture.runtime.grantAgentAccess(parentRecord.id, peer.str("id")!!)
            val granted = runBlocking { fixture.runtime.readAgent(parentRecord, peer.str("id")!!) }
            assertTrue(granted.contains("\"status\""))
            assertTrue(granted.contains("\"cost\""))
            assertFalse(granted.contains("event_kind"))

            val summary = runBlocking { fixture.runtime.readAgent(parentRecord, children.first()) }
            assertTrue(summary.contains("\"duration_ms\""))
            assertTrue(summary.contains("\"artifacts\""))
        }

        withRuntime("part-c-timeout") { fixture ->
            val config = fixture.service.createConfig(
                fixture.owner, fixture.project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"subagents":{"fork":{"type":"self"}},"subagent_timeout_ms":20}""",
                "json",
            )
            val compiled = compileAgentConfig(parseConfigSource(config.str("source")!!, "json"))
            val parent = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "") }
            val child = runBlocking { fixture.runtime.spawn(fixture.store.get("agent", parent.str("id")!!)!!, compiled, "fork", "slow") }
            Thread.sleep(40)
            runBlocking { fixture.runtime.enforceSubagentTimeouts() }
            assertEquals("stopped", fixture.store.get("agent", child)!!.data.str("state"))
        }

        withRuntime("part-c-budget") { fixture ->
            fixture.service.createBudget(fixture.owner, "project", fixture.project, "month", "0.0000005")
            val config = fixture.service.createConfig(
                fixture.owner, fixture.project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"subagents":{"fork":{"type":"self"}}}""",
                "json",
            )
            val parent = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "spend") }
            runBlocking { fixture.runtime.drainOnce() }
            val compiled = compileAgentConfig(parseConfigSource(config.str("source")!!, "json"))
            val blockedSpawn = assertFailsWith<PlatformException> {
                runBlocking { fixture.runtime.spawn(fixture.store.get("agent", parent.str("id")!!)!!, compiled, "fork", "more") }
            }
            assertEquals(402, blockedSpawn.status)
            val blockedDelivery = assertFailsWith<PlatformException> {
                runBlocking { fixture.runtime.submit(fixture.owner, fixture.project, parent.str("id")!!, "req-over", "again", "enqueue") }
            }
            assertEquals(402, blockedDelivery.status)
            val usage = fixture.store.get("usage", "usage-${parent.str("id")}")!!.data
            assertTrue((usage.str("amount")?.toDoubleOrNull() ?: 0.0) > 0.0)
            assertTrue(usage.str("source") in setOf("estimate", "catalog"))
        }
    }

    @Test fun busyAndPublishStayIncrementalAndSteerMeansNextTurn() {
        withRuntime("part-c-hot") { fixture ->
            val agent = launchAgent(fixture, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
            runBlocking {
                fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-one", "hello", "enqueue")
                fixture.runtime.drainOnce()
            }
            repeat(40) { index ->
                fixture.store.put(
                    "input", "hist-$index",
                    jsonOf(
                        "id" to "hist-$index", "agent_id" to "other-$index", "state" to "delivered",
                        "text" to "old", "answer_published" to true, "run_status" to "COMPLETED",
                    ),
                    fixture.owner.orgId, fixture.project,
                )
                fixture.store.appendEvent(fixture.project, agent, jsonOf("event_kind" to "noise", "n" to index))
            }
            val eventsBefore = fixture.store.eventQueries
            runBlocking { fixture.runtime.publishCompletedAnswers() }
            assertEquals(eventsBefore, fixture.store.eventQueries)
            val record = fixture.store.get("agent", agent)!!
            assertFalse(runBlocking { fixture.runtime.busy(record) })
            val published = fixture.store.events(agent).count { it.second.str("event_kind") == "assistant_message" }
            runBlocking { fixture.runtime.publishCompletedAnswers() }
            val again = fixture.store.events(agent).count { it.second.str("event_kind") == "assistant_message" }
            assertEquals(published, again)
        }

        withRuntime("part-c-steer", hang = true) { fixture ->
            val agent = launchAgent(fixture, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
            val record = fixture.store.get("agent", agent)!!
            runBlocking {
                fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-head", "hello", "enqueue")
                coroutineScope {
                    val running = async(Dispatchers.Default) { fixture.runtime.drainOnce() }
                    val principal = record.data.str("principal")!!
                    val deadline = System.currentTimeMillis() + 3_000
                    while (fixture.runtime.supervisor.status(agent, principal, "req-head")?.status != "RUNNING" &&
                        System.currentTimeMillis() < deadline
                    ) {
                        delay(20)
                    }
                    fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-next", "later", "next_turn")
                    fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-legacy", "compat", "steer")
                    fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-priority", "prio", "priority")
                    assertEquals("next_turn", fixture.store.get("input", "req-next")!!.data.str("mode"))
                    assertEquals("next_turn", fixture.store.get("input", "req-legacy")!!.data.str("mode"))
                    assertEquals("next_turn", fixture.store.get("input", "req-priority")!!.data.str("mode"))
                    assertEquals("delivered", fixture.store.get("input", "req-next")!!.data.str("state"))
                    assertEquals("RUNNING", fixture.runtime.supervisor.status(agent, principal, "req-head")?.status)
                    running.cancel()
                    running.join()
                }
            }
        }
    }
}

private class PartCFixture(
    val store: PlatformStore,
    val sessions: SqliteDurableStore,
    val service: PlatformService,
    val runtime: PlatformRuntime,
    val owner: Principal,
    val project: String,
) : AutoCloseable {
    override fun close() {
        runtime.close()
        sessions.close()
        store.close()
    }
}

private fun withRuntime(prefix: String, hang: Boolean = false, allowPrivate: Boolean = true, block: (PartCFixture) -> Unit) {
    val dir = Files.createTempDirectory(prefix)
    val store = PlatformStore.open(dir.resolve("platform.db"))
    val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
    val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, allowPrivate)
    val runtime = PlatformRuntime(service, sessions, HttpFetch(allowPrivate), ModelStream { _, _ ->
        if (hang) awaitCancellation()
        Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
    })
    val boot = service.bootstrap("owner@example.com", "password", "acme")
    val owner = service.authenticate("Bearer ${boot.str("token")}")
    PartCFixture(store, sessions, service, runtime, owner, boot.str("project_id")!!).use(block)
}

private fun launchAgent(fixture: PartCFixture, source: String): String {
    val config = fixture.service.createConfig(fixture.owner, fixture.project, source, "json")
    return runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "") }.str("id")!!
}
