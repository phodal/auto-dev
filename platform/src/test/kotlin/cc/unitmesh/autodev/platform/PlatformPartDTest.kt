package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PlatformPartDTest {
    @Test fun legacyApiKeysKeepAdminOrOperatorDefaults() {
        val dir = Files.createTempDirectory("part-d-legacy-keys")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val boot = service.bootstrap("owner@example.com", "password", "acme")
        val token = boot.str("token")!!
        val key = store.list("api_key").single()
        store.put("api_key", key.id, JsonObject(key.data.filterKeys { it != "role" && it != "project_ids" && it != "org_id" }), key.orgId)
        val principal = service.authenticate("Bearer $token")
        assertEquals("admin", principal.role)
        assertEquals(null, principal.projectIds)
        val orgToken = service.issueOrgKey(principal, "legacy-org").str("token")!!
        val orgKey = store.list("api_key").first { it.data.str("name") == "legacy-org" }
        store.put("api_key", orgKey.id, JsonObject(orgKey.data.filterKeys { it != "role" && it != "project_ids" }), orgKey.orgId)
        assertEquals("admin", service.authenticate("Bearer $orgToken").role)
        store.close()
        dir.toFile().deleteRecursively()
    }

    @Test fun viewerCannotLaunchAndProjectAllowlistHidesOtherProjects() = testApplication {
        val fixture = fixture("part-d-rbac")
        application { platformApi(fixture.service, fixture.runtime) }
        val boot = bootstrap()
        val other = fixture.service.createProject(fixture.service.authenticate("Bearer ${boot.token}"), "other")
        val viewer = fixture.service.issueOrgKey(
            fixture.service.authenticate("Bearer ${boot.token}"),
            "viewer",
            "viewer",
            listOf(boot.project),
        ).str("token")!!
        val denied = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agents") {
            header(HttpHeaders.Authorization, "Bearer $viewer")
            contentType(ContentType.Application.Json)
            setBody("""{"config":"missing","message":"nope"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, denied.status)
        val hidden = client.get("/api/v1/orgs/${boot.org}/projects/${other.str("id")}/agents") {
            header(HttpHeaders.Authorization, "Bearer $viewer")
        }
        assertEquals(HttpStatusCode.NotFound, hidden.status)
        val listed = client.get("/api/v1/orgs/${boot.org}/projects") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
        }
        assertEquals(HttpStatusCode.OK, listed.status)
        fixture.close()
    }

    @Test fun launchPersistsRunSnapshotAndResumeRejectsSchemaMismatch() = testApplication {
        val fixture = fixture("part-d-snapshot")
        application { platformApi(fixture.service, fixture.runtime) }
        val boot = bootstrap()
        val config = createConfig(boot)
        val launched = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agents") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"config":"${config.str("id")}"}""")
        }
        assertEquals(HttpStatusCode.OK, launched.status)
        val agent = platformJson.parseToJsonElement(launched.bodyAsText()).jsonObject
        assertNotNull(agent.str("agent_version"))
        assertEquals(1, agent.int("runtime_schema_version"))
        assertNotNull(agent.str("tool_manifest_hash"))
        fixture.runtime.runtimeSchemaVersion = 2
        val conflict = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agents/${agent.str("id")}/inputs") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"text":"resume"}""")
        }
        assertEquals(HttpStatusCode.Conflict, conflict.status)
        val body = platformJson.parseToJsonElement(conflict.bodyAsText()).jsonObject
        assertEquals(1, body.int("expected_runtime_schema_version"))
        assertEquals(2, body.int("current_runtime_schema_version"))
        fixture.close()
    }

    @Test fun machineHubPersistsHeartbeatAndFencesTakenOverLease() {
        val dir = Files.createTempDirectory("part-d-lease")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val first = MachineHub(store, "replica-a", leaseTtlMillis = 1_000)
        first.heartbeat("mch-1", now = 1_000)
        assertTrue(first.isOnline("mch-1", now = 1_500))
        assertEquals("replica-a", first.leaseView("mch-1")!!.str("owner_replica_id"))
        val restarted = MachineHub(store, "replica-a", leaseTtlMillis = 1_000)
        assertTrue(restarted.isOnline("mch-1", now = 1_500))
        val second = MachineHub(store, "replica-b", leaseTtlMillis = 1_000)
        second.heartbeat("mch-1", now = 1_800)
        assertEquals("replica-a", second.leaseView("mch-1")!!.str("owner_replica_id"))
        second.heartbeat("mch-1", now = 3_000)
        assertEquals("replica-b", second.leaseView("mch-1")!!.str("owner_replica_id"))
        val generation = second.leaseView("mch-1")!!.long("lease_generation")!!
        first.heartbeat("mch-1", now = 3_100)
        assertEquals("replica-b", first.leaseView("mch-1")!!.str("owner_replica_id"))
        assertEquals(generation, first.leaseView("mch-1")!!.long("lease_generation"))
        assertFalse(first.holdsLease("mch-1", now = 3_100))
        assertTrue(second.holdsLease("mch-1", now = 3_100))
        store.close()
        dir.toFile().deleteRecursively()
    }

    @Test fun retentionDryRunKeepsDataAndIsolatesFailures() {
        val dir = Files.createTempDirectory("part-d-retention")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), reply())
        val maintenance = Maintenance(
            service, runtime, HttpFetch(true),
            RetentionPolicy(eventTtlMillis = 10, logTtlMillis = 10, artifactTtlMillis = 10, dryRun = true),
        )
        store.appendEvent("proj", "agt", jsonOf("event_kind" to "old"), now = 1)
        store.put("artifact", "art-old", jsonOf("id" to "art-old", "agent_id" to "agt", "name" to "old"), "org", "proj", now = 1)
        store.putBlob("artifact", "art-old", "payload".toByteArray(), "text/plain")
        val dry = maintenance.cleanupRetention(now = 100, dryRun = true)
        assertEquals(true, dry.bool("dry_run"))
        assertTrue((dry.int("deleted") ?: 0) >= 1)
        assertEquals(1, store.events("agt").size)
        assertNotNull(store.get("artifact", "art-old"))
        val live = Maintenance(
            service, runtime, HttpFetch(true),
            RetentionPolicy(eventTtlMillis = 10, logTtlMillis = 10, artifactTtlMillis = 10, dryRun = false),
        )
        val cleaned = live.cleanupRetention(now = 100, dryRun = false)
        assertTrue((cleaned.int("deleted") ?: 0) >= 1)
        assertEquals(0, store.events("agt").size)
        assertEquals(null, store.get("artifact", "art-old"))
        assertNotNull(store.list("retention_audit").firstOrNull())
        runtime.close()
        store.close()
        dir.toFile().deleteRecursively()
    }

    @Test fun containerPoolMachineDeclaresNetworkIsolation() {
        val machine = Record(
            "machine", "mch", "org", null,
            jsonOf("source_kind" to "container", "network" to "none"),
            0,
        )
        val caps = capabilitiesOf(machine)
        assertTrue(caps.networkIsolation)
        assertEquals("none", caps.liveRecovery)
    }

    private data class Boot(val token: String, val org: String, val project: String)
    private data class Fixture(
        val dir: java.nio.file.Path,
        val store: PlatformStore,
        val sessions: SqliteDurableStore,
        val service: PlatformService,
        val runtime: PlatformRuntime,
    ) {
        fun close() {
            runtime.close()
            store.close()
            dir.toFile().deleteRecursively()
        }
    }

    private fun fixture(name: String): Fixture {
        val dir = Files.createTempDirectory(name)
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), reply())
        runtime.containerRunner = FakeContainerRunner()
        return Fixture(dir, store, sessions, service, runtime)
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.bootstrap(): Boot {
        val boot = platformJson.parseToJsonElement(
            client.post("/api/v1/bootstrap") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"owner@example.com","password":"password","org_name":"acme"}""")
            }.bodyAsText()
        ).jsonObject
        return Boot(boot.str("token")!!, boot.str("org_id")!!, boot.str("project_id")!!)
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.createConfig(boot: Boot): JsonObject {
        val source = """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}"""
        return platformJson.parseToJsonElement(
            client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agent-configs") {
                header(HttpHeaders.Authorization, "Bearer ${boot.token}")
                contentType(ContentType.Application.Json)
                setBody("""{"source":${quote(source)},"source_format":"json"}""")
            }.bodyAsText()
        ).jsonObject
    }

    private fun reply() = ModelStream { _, _ ->
        Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
    }

    private fun quote(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
