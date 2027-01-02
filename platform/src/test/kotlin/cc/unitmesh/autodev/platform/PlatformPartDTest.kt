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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
        store.put("agent", "agt", jsonOf("id" to "agt", "state" to "stopped"), "org", "proj")
        store.appendEvent("proj", "agt", jsonOf("event_kind" to "old"), now = 1)
        store.put("artifact", "art-old", jsonOf("id" to "art-old", "agent_id" to "agt", "name" to "old"), "org", "proj", now = 1)
        store.putBlob("artifact", "art-old", "payload".toByteArray(), "text/plain")
        val dry = maintenance.cleanupRetention(now = 100, dryRun = true)
        assertEquals(true, dry.bool("dry_run"))
        assertTrue((dry.int("deleted") ?: 0) >= 1)
        assertEquals(1, store.events("agt").size)
        assertNotNull(store.get("artifact", "art-old"))
        assertEquals(0, store.list("retention_audit").size)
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

    @Test fun containerRunCommandReachesContainerRunner() = testApplication {
        val fixture = fixture("part-d-container-run")
        application { platformApi(fixture.service, fixture.runtime) }
        val boot = bootstrap()
        val config = createConfig(boot)
        val launched = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agents") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"config":"${config.str("id")}"}""")
        }
        val agent = platformJson.parseToJsonElement(launched.bodyAsText()).jsonObject
        val principal = fixture.service.authenticate("Bearer ${boot.token}")
        val pool = fixture.service.createPool(principal, "docker-pool", "docker", fixture.dir.resolve("pool").toString())
        val machine = fixture.runtime.createPoolMachine(fixture.store.get("agent", agent.str("id")!!)!!, pool.str("id"))
        val result = runBlocking {
            fixture.runtime.runCommand(
                fixture.store.get("agent", agent.str("id")!!)!!,
                jsonOf("command" to "echo container-ok", "machine_id" to machine.str("id")),
            )
        }
        assertTrue(fixture.containers.execs.any { args -> args.any { it.contains("echo container-ok") } })
        assertTrue(result.contains("ok"))
        fixture.close()
    }

    @Test fun personalAndOrgKeysCannotEscalateRoleOrProjectScope() = testApplication {
        val fixture = fixture("part-d-key-scope")
        application { platformApi(fixture.service, fixture.runtime) }
        val boot = bootstrap()
        val other = fixture.service.createProject(fixture.service.authenticate("Bearer ${boot.token}"), "other")
        val viewer = client.post("/api/v1/me/api-keys") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"viewer-pat","role":"viewer"}""")
        }
        assertEquals(HttpStatusCode.OK, viewer.status)
        val viewerToken = platformJson.parseToJsonElement(viewer.bodyAsText()).jsonObject.str("token")!!
        val escalate = client.post("/api/v1/me/api-keys") {
            header(HttpHeaders.Authorization, "Bearer $viewerToken")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"admin-pat","role":"admin"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, escalate.status)
        val scoped = client.post("/api/v1/me/api-keys") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"scoped","role":"operator","project_ids":["${boot.project}"]}""")
        }
        val scopedToken = platformJson.parseToJsonElement(scoped.bodyAsText()).jsonObject.str("token")!!
        val unrestricted = client.post("/api/v1/me/api-keys") {
            header(HttpHeaders.Authorization, "Bearer $scopedToken")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"widen","role":"operator"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, unrestricted.status)
        val foreign = client.post("/api/v1/me/api-keys") {
            header(HttpHeaders.Authorization, "Bearer $scopedToken")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"foreign","role":"operator","project_ids":["${other.str("id")}"]}""")
        }
        assertEquals(HttpStatusCode.Forbidden, foreign.status)
        val projectAdmin = fixture.service.issueOrgKey(
            fixture.service.authenticate("Bearer ${boot.token}"),
            "project-admin",
            "admin",
            listOf(boot.project),
        ).str("token")!!
        val orgWide = client.post("/api/v1/orgs/${boot.org}/api-keys") {
            header(HttpHeaders.Authorization, "Bearer $projectAdmin")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"org-wide","role":"admin"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, orgWide.status)
        val secrets = client.get("/api/v1/orgs/${boot.org}/secrets") {
            header(HttpHeaders.Authorization, "Bearer $projectAdmin")
        }
        assertEquals(HttpStatusCode.Forbidden, secrets.status)
        fixture.close()
    }

    @Test fun viewerCannotUploadAttachments() = testApplication {
        val fixture = fixture("part-d-attach")
        application { platformApi(fixture.service, fixture.runtime) }
        val boot = bootstrap()
        val config = createConfig(boot)
        val launched = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agents") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"config":"${config.str("id")}"}""")
        }
        val agent = platformJson.parseToJsonElement(launched.bodyAsText()).jsonObject.str("id")!!
        val viewer = fixture.service.issueOrgKey(
            fixture.service.authenticate("Bearer ${boot.token}"),
            "viewer",
            "viewer",
            listOf(boot.project),
        ).str("token")!!
        val denied = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agents/$agent/attachments") {
            header(HttpHeaders.Authorization, "Bearer $viewer")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"note.txt","content_base64":"aGVsbG8=","content_type":"text/plain"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, denied.status)
        fixture.close()
    }

    @Test fun ownedRecordsStayInsideCallerProjects() = testApplication {
        val fixture = fixture("part-d-owned")
        application { platformApi(fixture.service, fixture.runtime) }
        val boot = bootstrap()
        val admin = fixture.service.authenticate("Bearer ${boot.token}")
        val other = fixture.service.createProject(admin, "other")
        val otherConfig = fixture.service.createConfig(
            admin, other.str("id")!!,
            """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""",
            "json",
        )
        val profile = fixture.service.createProfile(admin, other.str("id")!!, "other-profile", otherConfig.str("id")!!)
        val skill = fixture.service.createSkill(admin, "other-skill", "v1", "secret-body", other.str("id"))
        val scoped = fixture.service.issueOrgKey(admin, "scoped-op", "operator", listOf(boot.project)).str("token")!!
        val skillWrite = client.post("/api/v1/orgs/${boot.org}/skills/${skill.str("id")}") {
            header(HttpHeaders.Authorization, "Bearer $scoped")
            contentType(ContentType.Application.Json)
            setBody("""{"description":"leak","body":"nope"}""")
        }
        assertEquals(HttpStatusCode.NotFound, skillWrite.status)
        val skillRead = client.get("/api/v1/orgs/${boot.org}/skills/${skill.str("id")}/revisions") {
            header(HttpHeaders.Authorization, "Bearer $scoped")
        }
        assertEquals(HttpStatusCode.NotFound, skillRead.status)
        val moved = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agent-profiles/${profile.str("id")}/config") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"config_id":"${otherConfig.str("id")}"}""")
        }
        assertEquals(HttpStatusCode.NotFound, moved.status)
        fixture.close()
    }

    @Test fun persistedPollDoesNotReplayLocalQueue() {
        val dir = Files.createTempDirectory("part-d-poll")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val first = MachineHub(store, "replica-a", leaseTtlMillis = 1_000)
        val started = System.currentTimeMillis()
        first.heartbeat("mch-1", now = started)
        val job = first.enqueue("mch-1", "process.start", jsonOf("command" to "pwd"))
        val cancel = first.enqueue("mch-1", "process.cancel", jsonOf("process_id" to "prc"))
        val second = MachineHub(store, "replica-b", leaseTtlMillis = 1_000)
        second.heartbeat("mch-1", now = started + 2_000)
        val claimedCancel = second.pollCancel("mch-1", now = started + 2_000)
        assertEquals(cancel.id, claimedCancel!!.id)
        val claimed = second.poll("mch-1", now = started + 2_000)
        assertEquals(job.id, claimed!!.id)
        store.put(
            "machine_job", job.id,
            jsonOf("id" to job.id, "machine_id" to "mch-1", "kind" to job.kind, "payload" to job.payload, "state" to "completed"),
        )
        store.put(
            "machine_job", cancel.id,
            jsonOf("id" to cancel.id, "machine_id" to "mch-1", "kind" to cancel.kind, "payload" to cancel.payload, "state" to "completed"),
        )
        first.heartbeat("mch-1", now = started + 4_000)
        assertNull(first.poll("mch-1", now = started + 4_000))
        assertNull(first.pollCancel("mch-1", now = started + 4_000))
        store.close()
        dir.toFile().deleteRecursively()
    }

    @Test fun markOfflineMakesMachineNotOnline() {
        val dir = Files.createTempDirectory("part-d-offline")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val hub = MachineHub(store, "replica-a", leaseTtlMillis = 30_000)
        hub.heartbeat("mch-1", now = 1_000)
        assertTrue(hub.isOnline("mch-1", now = 1_500))
        hub.markOffline("mch-1")
        assertFalse(hub.isOnline("mch-1", now = 1_500))
        store.close()
        dir.toFile().deleteRecursively()
    }

    @Test fun retentionCleanupHonorsIntervalDryRunAndActiveSessions() {
        val dir = Files.createTempDirectory("part-d-retention-interval")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), reply())
        store.put("agent", "agt-live", jsonOf("id" to "agt-live", "state" to "running"), "org", "proj")
        store.put("agent", "agt-done", jsonOf("id" to "agt-done", "state" to "stopped"), "org", "proj")
        store.appendEvent("proj", "agt-live", jsonOf("event_kind" to "old"), now = 1)
        store.appendEvent("proj", "agt-done", jsonOf("event_kind" to "old"), now = 1)
        val maintenance = Maintenance(
            service, runtime, HttpFetch(true),
            RetentionPolicy(eventTtlMillis = 10, logTtlMillis = 10, artifactTtlMillis = 10, dryRun = false, cleanupIntervalMillis = 60_000),
        )
        runBlocking { maintenance.runOnce(100_000) }
        assertEquals(1, store.events("agt-live").size)
        assertEquals(0, store.events("agt-done").size)
        val audits = store.list("retention_audit").size
        store.appendEvent("proj", "agt-done", jsonOf("event_kind" to "later"), now = 2)
        runBlocking { maintenance.runOnce(100_100) }
        assertEquals(1, store.events("agt-done").size)
        assertEquals(audits, store.list("retention_audit").size)
        val dry = Maintenance(
            service, runtime, HttpFetch(true),
            RetentionPolicy(eventTtlMillis = 10, dryRun = true),
        )
        dry.cleanupRetention(now = 100, dryRun = true)
        assertEquals(0, store.list("retention_audit").size - audits)
        runtime.close()
        store.close()
        dir.toFile().deleteRecursively()
    }

    @Test fun idleSessionKeepsEventsAndArtifactsUntilStopped() {
        val dir = Files.createTempDirectory("part-d-idle-retention")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), reply())
        store.put("agent", "agt-idle", jsonOf("id" to "agt-idle", "state" to "idle"), "org", "proj")
        store.put(
            "input", "req-done",
            jsonOf("id" to "req-done", "agent_id" to "agt-idle", "state" to "delivered", "run_status" to "COMPLETED"),
            "org", "proj",
        )
        store.appendEvent("proj", "agt-idle", jsonOf("event_kind" to "old"), now = 1)
        store.put("artifact", "art-idle", jsonOf("id" to "art-idle", "agent_id" to "agt-idle", "name" to "keep"), "org", "proj", now = 1)
        store.putBlob("artifact", "art-idle", "payload".toByteArray(), "text/plain")
        store.put("agent", "agt-stopped", jsonOf("id" to "agt-stopped", "state" to "stopped"), "org", "proj")
        store.appendEvent("proj", "agt-stopped", jsonOf("event_kind" to "old"), now = 1)
        store.put("artifact", "art-stopped", jsonOf("id" to "art-stopped", "agent_id" to "agt-stopped", "name" to "drop"), "org", "proj", now = 1)
        store.putBlob("artifact", "art-stopped", "payload".toByteArray(), "text/plain")
        val maintenance = Maintenance(
            service, runtime, HttpFetch(true),
            RetentionPolicy(eventTtlMillis = 10, logTtlMillis = 10, artifactTtlMillis = 10, dryRun = false),
        )
        maintenance.cleanupRetention(now = 100, dryRun = false)
        assertEquals(1, store.events("agt-idle").size)
        assertNotNull(store.get("artifact", "art-idle"))
        assertEquals(0, store.events("agt-stopped").size)
        assertEquals(null, store.get("artifact", "art-stopped"))
        runtime.close()
        store.close()
        dir.toFile().deleteRecursively()
    }

    @Test fun personalKeyRoleIsCappedByCurrentMembership() {
        val dir = Files.createTempDirectory("part-d-role-cap")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val boot = service.bootstrap("owner@example.com", "password", "acme")
        val admin = service.authenticate("Bearer ${boot.str("token")}")
        val personal = service.issuePersonalKey(admin, "laptop", "admin").str("token")!!
        assertEquals("admin", service.authenticate("Bearer $personal").role)
        val memberId = "${boot.str("org_id")}:${boot.str("user_id")}"
        val member = store.get("member", memberId)!!
        store.put("member", memberId, JsonObject(member.data + ("role" to kotlinx.serialization.json.JsonPrimitive("viewer"))), boot.str("org_id"))
        assertEquals("viewer", service.authenticate("Bearer $personal").role)
        store.close()
        dir.toFile().deleteRecursively()
    }

    @Test fun usageAndMachineListingRespectProjectScopeAndContainers() = testApplication {
        val fixture = fixture("part-d-usage")
        application { platformApi(fixture.service, fixture.runtime) }
        val boot = bootstrap()
        val other = fixture.service.createProject(fixture.service.authenticate("Bearer ${boot.token}"), "other")
        fixture.store.put(
            "usage", "usage-a",
            jsonOf("id" to "usage-a", "project_id" to boot.project, "amount" to "1"),
            boot.org, boot.project,
        )
        fixture.store.put(
            "usage", "usage-b",
            jsonOf("id" to "usage-b", "project_id" to other.str("id"), "amount" to "2"),
            boot.org, other.str("id"),
        )
        fixture.store.put(
            "machine", "mch-ctr",
            jsonOf("id" to "mch-ctr", "name" to "ctr", "source_kind" to "container", "lifecycle_state" to "active"),
            boot.org,
        )
        val scoped = fixture.service.issueOrgKey(
            fixture.service.authenticate("Bearer ${boot.token}"),
            "usage-viewer",
            "viewer",
            listOf(boot.project),
        ).str("token")!!
        val usage = client.get("/api/v1/orgs/${boot.org}/usage") {
            header(HttpHeaders.Authorization, "Bearer $scoped")
        }
        val usageBody = platformJson.parseToJsonElement(usage.bodyAsText()).jsonArray
        assertEquals(1, usageBody.size)
        assertEquals(boot.project, usageBody.single().jsonObject.str("project_id"))
        val machines = client.get("/api/v1/orgs/${boot.org}/machines") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
        }
        val listed = platformJson.parseToJsonElement(machines.bodyAsText()).jsonArray
            .map { it.jsonObject }
            .first { it.str("id") == "mch-ctr" }
        assertEquals("online", listed.str("connection_state"))
        fixture.close()
    }

    @Test fun incompatibleQueuedInputFailsAndUnblocksQueue() = testApplication {
        val fixture = fixture("part-d-queue")
        application { platformApi(fixture.service, fixture.runtime) }
        val boot = bootstrap()
        val config = createConfig(boot)
        val launched = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agents") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"config":"${config.str("id")}"}""")
        }
        val agent = platformJson.parseToJsonElement(launched.bodyAsText()).jsonObject
        val agentId = agent.str("id")!!
        fixture.store.put(
            "input", "req-old",
            jsonOf(
                "id" to "req-old", "agent_id" to agentId, "text" to "old", "mode" to "queued", "state" to "queued",
                "agent_version" to agent.str("agent_version"),
                "runtime_schema_version" to 1,
                "tool_manifest_hash" to agent.str("tool_manifest_hash"),
            ),
            boot.org, boot.project, now = 1,
        )
        fixture.runtime.runtimeSchemaVersion = 2
        fixture.store.put(
            "input", "req-new",
            jsonOf(
                "id" to "req-new", "agent_id" to agentId, "text" to "new", "mode" to "queued", "state" to "queued",
                "agent_version" to agent.str("agent_version"),
                "runtime_schema_version" to 2,
                "tool_manifest_hash" to agent.str("tool_manifest_hash"),
            ),
            boot.org, boot.project, now = 2,
        )
        runBlocking { fixture.runtime.deliverReadyInputs() }
        assertEquals("failed", fixture.store.get("input", "req-old")!!.data.str("state"))
        assertTrue(fixture.store.get("input", "req-old")!!.data.str("compatibility_error").orEmpty().contains("incompatible"))
        runBlocking { fixture.runtime.deliverReadyInputs() }
        assertEquals("delivered", fixture.store.get("input", "req-new")!!.data.str("state"))
        fixture.close()
    }

    @Test fun retentionCleansStoppedEventsWhenIdleSessionsFillTheOldWindow() {
        val dir = Files.createTempDirectory("part-d-retention-starve")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), reply())
        store.put("agent", "agt-idle", jsonOf("id" to "agt-idle", "state" to "idle"), "org", "proj")
        store.put("agent", "agt-running", jsonOf("id" to "agt-running", "state" to "running"), "org", "proj")
        store.put("agent", "agt-stopped", jsonOf("id" to "agt-stopped", "state" to "stopped"), "org", "proj")
        repeat(120) { store.appendEvent("proj", "agt-idle", jsonOf("event_kind" to "idle-old"), now = 1) }
        repeat(120) { store.appendEvent("proj", "agt-running", jsonOf("event_kind" to "running-old"), now = 1) }
        store.appendEvent("proj", "agt-stopped", jsonOf("event_kind" to "stopped-old"), now = 2)
        val maintenance = Maintenance(
            service, runtime, HttpFetch(true),
            RetentionPolicy(eventTtlMillis = 10, dryRun = false),
        )
        maintenance.cleanupRetention(now = 100, dryRun = false)
        assertEquals(120, store.events("agt-idle", limit = 200).size)
        assertEquals(120, store.events("agt-running", limit = 200).size)
        assertEquals(0, store.events("agt-stopped").size)
        runtime.close()
        store.close()
        dir.toFile().deleteRecursively()
    }

    @Test fun sourceRepoWorktreeIsMountedForContainerSessions() = testApplication {
        val dir = Files.createTempDirectory("part-d-container-worktree")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val repoParent = Files.createTempDirectory("part-d-container-repo-root")
        val repo = repoParent.resolve("repo").also { Files.createDirectories(it) }
        val service = PlatformService(
            store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true,
            allowedRepoRoots = listOf(repoParent),
        )
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), reply())
        val containers = FakeContainerRunner()
        runtime.containerRunner = { containers }
        application { platformApi(service, runtime) }
        val boot = bootstrap()
        git(repo, "init", "-q")
        git(repo, "config", "user.email", "dev@example.com")
        git(repo, "config", "user.name", "dev")
        Files.writeString(repo.resolve("README.md"), "base\n")
        git(repo, "add", ".")
        git(repo, "commit", "-qm", "init")
        val setRepo = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/repo") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"source_repo":"$repo"}""")
        }
        assertEquals(HttpStatusCode.OK, setRepo.status, setRepo.bodyAsText())
        val config = createConfig(boot)
        val launched = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agents") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"config":"${config.str("id")}"}""")
        }
        val agent = platformJson.parseToJsonElement(launched.bodyAsText()).jsonObject
        val worktree = Path.of(agent.str("workspace")!!)
        val principal = service.authenticate("Bearer ${boot.token}")
        val pool = service.createPool(principal, "docker-pool", "docker", dir.resolve("pool").toString())
        val machine = runtime.createPoolMachine(store.get("agent", agent.str("id")!!)!!, pool.str("id"))
        val machineWorkspace = Path.of(machine.str("workspace")!!)
        runBlocking {
            runtime.runCommand(
                store.get("agent", agent.str("id")!!)!!,
                jsonOf("command" to "pwd", "machine_id" to machine.str("id")),
            )
        }
        assertTrue(containers.created.isNotEmpty())
        val spec = containers.created.last()
        val mounted = spec.workdir.toAbsolutePath().normalize()
        assertEquals(worktree.toAbsolutePath().normalize(), mounted)
        assertTrue(mounted != machineWorkspace.toAbsolutePath().normalize())
        val gitDir = Path.of(Files.readString(worktree.resolve(".git")).trim().removePrefix("gitdir:").trim())
            .toAbsolutePath().normalize()
        assertTrue(spec.extraMounts.any { it.source.toAbsolutePath().normalize() == gitDir })
        runtime.close()
        store.close()
        dir.toFile().deleteRecursively()
        repoParent.toFile().deleteRecursively()
    }

    @Test fun deletingContainerPoolMachineRemovesLeftoverAfterRestart() {
        val dir = Files.createTempDirectory("part-d-container-reclaim")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val first = PlatformRuntime(service, sessions, HttpFetch(true), reply())
        val firstRunner = FakeContainerRunner()
        first.containerRunner = { firstRunner }
        val boot = service.bootstrap("owner@example.com", "password", "acme")
        val principal = service.authenticate("Bearer ${boot.str("token")}")
        val config = service.createConfig(
            principal, boot.str("project_id")!!,
            """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""",
            "json",
        )
        val launched = runBlocking {
            first.launch(principal, boot.str("project_id")!!, config.str("id"), null, "")
        }
        val agent = store.get("agent", launched.str("id")!!)!!
        val pool = service.createPool(principal, "docker-pool", "docker", dir.resolve("pool").toString())
        val machine = first.createPoolMachine(agent, pool.str("id"))
        val machineId = machine.str("id")!!
        runBlocking {
            first.runCommand(store.get("agent", agent.id)!!, jsonOf("command" to "pwd", "machine_id" to machineId))
        }
        first.close()

        val restartedSessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val restarted = PlatformRuntime(service, restartedSessions, HttpFetch(true), reply())
        val restartedRunner = FakeContainerRunner()
        restartedRunner.seedLeftover("autodev-$machineId", "leftover-$machineId", running = true, owner = "autodev-$machineId")
        restarted.containerRunner = { restartedRunner }
        restarted.deletePoolMachine(store.get("agent", agent.id)!!, machineId)
        assertTrue(restartedRunner.removed.contains("autodev-$machineId"))
        restarted.close()
        store.close()
        dir.toFile().deleteRecursively()
    }

    @Test fun byoFirstSourceRepoStillCreatesWorktreeForLaterContainerMachine() = testApplication {
        val dir = Files.createTempDirectory("part-d-byo-worktree")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val repoParent = Files.createTempDirectory("part-d-byo-repo-root")
        val repo = repoParent.resolve("repo").also { Files.createDirectories(it) }
        val service = PlatformService(
            store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true,
            allowedRepoRoots = listOf(repoParent),
        )
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), reply())
        val containers = FakeContainerRunner()
        runtime.containerRunner = { containers }
        application { platformApi(service, runtime) }
        val boot = bootstrap()
        git(repo, "init", "-q")
        git(repo, "config", "user.email", "dev@example.com")
        git(repo, "config", "user.name", "dev")
        Files.writeString(repo.resolve("README.md"), "base\n")
        git(repo, "add", ".")
        git(repo, "commit", "-qm", "init")
        val setRepo = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/repo") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"source_repo":"$repo"}""")
        }
        assertEquals(HttpStatusCode.OK, setRepo.status, setRepo.bodyAsText())
        val principal = service.authenticate("Bearer ${boot.token}")
        val byo = service.createMachine(principal, "byo-box")
        Files.createDirectories(dir.resolve("machines").resolve(byo.str("id")!!))
        service.machines.heartbeat(byo.str("id")!!)
        service.grant(principal, "machine", byo.str("id")!!, boot.project)
        val pool = service.createPool(principal, "docker-pool", "docker", dir.resolve("pool").toString())
        service.grant(principal, "pool", pool.str("id")!!, boot.project)
        val config = platformJson.parseToJsonElement(
            client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agent-configs") {
                header(HttpHeaders.Authorization, "Bearer ${boot.token}")
                contentType(ContentType.Application.Json)
                setBody(
                    """{"source":${quote("""{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"machine_sources":[{"machine_name":"byo-box"},{"machine_pool_name":"docker-pool"}]}""")},""" +
                        """"source_format":"json"}""",
                )
            }.bodyAsText()
        ).jsonObject
        val launched = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agents") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"config":"${config.str("id")}"}""")
        }
        assertEquals(HttpStatusCode.OK, launched.status, launched.bodyAsText())
        val agent = platformJson.parseToJsonElement(launched.bodyAsText()).jsonObject
        val worktree = Path.of(agent.str("workspace")!!)
        assertTrue(Files.isRegularFile(worktree.resolve(".git")))
        assertTrue(Files.readString(worktree.resolve(".git")).trim().startsWith("gitdir:"))
        assertTrue(worktree.toAbsolutePath().normalize() != Path.of(byo.str("workspace")!!).toAbsolutePath().normalize())
        val containerMachine = runtime.listMachines(store.get("agent", agent.str("id")!!)!!)
            .map { it.str("machine_id")!! }
            .map { store.get("machine", it)!! }
            .first { it.data.str("source_kind") == "container" }
        runBlocking {
            runtime.runCommand(
                store.get("agent", agent.str("id")!!)!!,
                jsonOf("command" to "pwd", "machine_id" to containerMachine.id),
            )
        }
        assertTrue(containers.created.isNotEmpty())
        assertEquals(worktree.toAbsolutePath().normalize(), containers.created.last().workdir.toAbsolutePath().normalize())
        runtime.close()
        store.close()
        dir.toFile().deleteRecursively()
        repoParent.toFile().deleteRecursively()
    }

    @Test fun restartDeleteRemovesLeftoversFromEveryBoundProject() {
        val dir = Files.createTempDirectory("part-d-reclaim-projects")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val first = PlatformRuntime(service, sessions, HttpFetch(true), reply())
        first.containerRunner = { FakeContainerRunner() }
        val boot = service.bootstrap("owner@example.com", "password", "acme")
        val principal = service.authenticate("Bearer ${boot.str("token")}")
        val config = service.createConfig(
            principal, boot.str("project_id")!!,
            """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""",
            "json",
        )
        val launched = runBlocking { first.launch(principal, boot.str("project_id")!!, config.str("id"), null, "") }
        val agent = store.get("agent", launched.str("id")!!)!!
        val pool = service.createPool(principal, "docker-pool", "docker", dir.resolve("pool").toString())
        val machine = first.createPoolMachine(agent, pool.str("id"))
        val machineId = machine.str("id")!!
        val other = service.createProject(principal, "other")
        val otherWorkspace = dir.resolve("other-worktree").also { Files.createDirectories(it) }
        store.put(
            "agent", "agt-other",
            jsonOf("id" to "agt-other", "state" to "idle", "workspace" to otherWorkspace.toString()),
            boot.str("org_id"), other.str("id"),
        )
        store.put(
            "binding", "bnd-other",
            jsonOf("id" to "bnd-other", "agent_id" to "agt-other", "machine_id" to machineId, "state" to "attached"),
            boot.str("org_id"), other.str("id"),
        )
        first.close()

        val restarted = PlatformRuntime(service, SqliteDurableStore.open(dir.resolve("sessions.db")), HttpFetch(true), reply())
        val restartedRunner = FakeContainerRunner()
        val hashed = ContainerEnvRegistry.containerName(
            machineId,
            otherWorkspace,
            Path.of(machine.str("workspace")!!),
        )
        restartedRunner.seedLeftover("autodev-$machineId", "leftover-default", running = true, owner = "autodev-$machineId")
        restartedRunner.seedLeftover(hashed, "leftover-other", running = true, owner = hashed)
        restarted.containerRunner = { restartedRunner }
        restarted.deletePoolMachine(store.get("agent", agent.id)!!, machineId)
        assertTrue(restartedRunner.removed.contains("autodev-$machineId"))
        assertTrue(restartedRunner.removed.contains(hashed))
        restarted.close()
        store.close()
        dir.toFile().deleteRecursively()
    }

    @Test fun failedContainerRemoveKeepsMachineRecord() {
        val dir = Files.createTempDirectory("part-d-reclaim-fail")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), reply())
        val runner = FakeContainerRunner()
        runtime.containerRunner = { runner }
        val boot = service.bootstrap("owner@example.com", "password", "acme")
        val principal = service.authenticate("Bearer ${boot.str("token")}")
        val config = service.createConfig(
            principal, boot.str("project_id")!!,
            """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""",
            "json",
        )
        val launched = runBlocking { runtime.launch(principal, boot.str("project_id")!!, config.str("id"), null, "") }
        val agent = store.get("agent", launched.str("id")!!)!!
        val pool = service.createPool(principal, "docker-pool", "docker", dir.resolve("pool").toString())
        val machine = runtime.createPoolMachine(agent, pool.str("id"))
        val machineId = machine.str("id")!!
        runner.failRemove = "disk busy"
        assertFailsWith<IllegalStateException> {
            runtime.deletePoolMachine(store.get("agent", agent.id)!!, machineId)
        }
        assertTrue(store.get("machine", machineId) != null)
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
        val containers: FakeContainerRunner,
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
        val containers = FakeContainerRunner()
        runtime.containerRunner = { containers }
        return Fixture(dir, store, sessions, service, runtime, containers)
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

    private fun git(cwd: Path, vararg args: String) {
        val process = ProcessBuilder(listOf("git", "-C", cwd.toString()) + args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(15, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
    }
}
