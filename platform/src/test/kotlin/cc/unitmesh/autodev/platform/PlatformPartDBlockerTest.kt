package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.durable.workflow.Decision
import cc.unitmesh.autodev.host.jvm.supervisor.SessionSpec
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlatformPartDBlockerTest {
    @Test fun persistedQueuedJobsExpireAndAreNotClaimedLater() {
        val dir = Files.createTempDirectory("part-d-job-expiry")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val hub = MachineHub(store, "replica-a", leaseTtlMillis = 30_000, jobTtlMillis = 1_000)
        val started = System.currentTimeMillis()
        hub.heartbeat("mch-1", now = started)
        val job = hub.enqueue("mch-1", "process.start", jsonOf("command" to "pwd"), ttlMillis = 1_000, now = started)
        val stored = store.get("machine_job", job.id)!!
        assertEquals(started + 1_000, stored.data.long("expires_at"))
        assertEquals("queued", stored.data.str("state"))
        hub.heartbeat("mch-1", now = started + 1_500)
        assertNull(hub.poll("mch-1", now = started + 1_500))
        assertEquals("expired", store.get("machine_job", job.id)!!.data.str("state"))
        store.close()
        dir.toFile().deleteRecursively()
    }

    @Test fun incompatibleConfigChangeIsRejectedWhileInputIsQueued() = testApplication {
        val fixture = fixture("part-d-config-queued")
        application { platformApi(fixture.service, fixture.runtime) }
        val boot = bootstrap()
        val config = createConfig(boot, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
        val launched = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agents") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"config":"${config.str("id")}"}""")
        }
        val agent = platformJson.parseToJsonElement(launched.bodyAsText()).jsonObject
        val agentId = agent.str("id")!!
        fixture.store.put(
            "input", "req-queued",
            jsonOf(
                "id" to "req-queued", "agent_id" to agentId, "text" to "later", "mode" to "queued", "state" to "queued",
                "agent_version" to agent.str("agent_version"),
                "runtime_schema_version" to agent.dataInt("runtime_schema_version"),
                "tool_manifest_hash" to agent.str("tool_manifest_hash"),
            ),
            boot.org, boot.project,
        )
        val incompatible = createConfig(
            boot,
            """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"write":{"enabled":true}}}""",
        )
        val changed = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agents/$agentId/config") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"config_id":"${incompatible.str("id")}"}""")
        }
        assertEquals(HttpStatusCode.Conflict, changed.status, changed.bodyAsText())
        assertEquals(config.str("id"), fixture.store.get("agent", agentId)!!.data.str("config_id"))
        assertEquals("queued", fixture.store.get("input", "req-queued")!!.data.str("state"))
        fixture.close()
    }

    @Test fun incompatibleConfigChangeIsRejectedWhileInputIsScheduled() = testApplication {
        val fixture = fixture("part-d-config-scheduled")
        application { platformApi(fixture.service, fixture.runtime) }
        val boot = bootstrap()
        val config = createConfig(boot, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
        val launched = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agents") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"config":"${config.str("id")}"}""")
        }
        val agent = platformJson.parseToJsonElement(launched.bodyAsText()).jsonObject
        val agentId = agent.str("id")!!
        fixture.store.put(
            "input", "req-scheduled",
            jsonOf(
                "id" to "req-scheduled", "agent_id" to agentId, "text" to "later", "mode" to "queued", "state" to "scheduled",
                "deliver_at" to (System.currentTimeMillis() + 60_000),
                "agent_version" to agent.str("agent_version"),
                "runtime_schema_version" to agent.dataInt("runtime_schema_version"),
                "tool_manifest_hash" to agent.str("tool_manifest_hash"),
            ),
            boot.org, boot.project,
        )
        val incompatible = createConfig(
            boot,
            """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"write":{"enabled":true}}}""",
        )
        val changed = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agents/$agentId/config") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"config_id":"${incompatible.str("id")}"}""")
        }
        assertEquals(HttpStatusCode.Conflict, changed.status, changed.bodyAsText())
        assertEquals(config.str("id"), fixture.store.get("agent", agentId)!!.data.str("config_id"))
        assertEquals("scheduled", fixture.store.get("input", "req-scheduled")!!.data.str("state"))
        fixture.close()
    }

    @Test fun incompatibleConfigChangeIsRejectedWhileRunIsInFlight() = testApplication {
        val fixture = fixture("part-d-config-inflight")
        application { platformApi(fixture.service, fixture.runtime) }
        val boot = bootstrap()
        val config = createConfig(boot, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
        val launched = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agents") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"config":"${config.str("id")}"}""")
        }
        val agent = platformJson.parseToJsonElement(launched.bodyAsText()).jsonObject
        val agentId = agent.str("id")!!
        fixture.store.put(
            "input", "req-running",
            jsonOf(
                "id" to "req-running", "agent_id" to agentId, "text" to "now", "mode" to "queued", "state" to "delivered",
                "run_status" to "RUNNING",
                "agent_version" to agent.str("agent_version"),
                "runtime_schema_version" to agent.dataInt("runtime_schema_version"),
                "tool_manifest_hash" to agent.str("tool_manifest_hash"),
            ),
            boot.org, boot.project,
        )
        val incompatible = createConfig(
            boot,
            """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"write":{"enabled":true}}}""",
        )
        val principal = fixture.service.authenticate("Bearer ${boot.token}")
        val failure = assertFailsWith<PlatformException> {
            runBlocking {
                fixture.runtime.changeConfig(principal, boot.project, agentId, incompatible.str("id")!!)
            }
        }
        assertEquals(409, failure.status)
        assertEquals(config.str("id"), fixture.store.get("agent", agentId)!!.data.str("config_id"))
        assertEquals("delivered", fixture.store.get("input", "req-running")!!.data.str("state"))
        fixture.close()
    }

    @Test fun deniedAndTimedOutRunsDoNotBlockConfigChange() = testApplication {
        val fixture = fixture("part-d-config-terminal")
        application { platformApi(fixture.service, fixture.runtime) }
        val boot = bootstrap()
        val principal = fixture.service.authenticate("Bearer ${boot.token}")
        val config = createConfig(boot, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
        val incompatible = createConfig(
            boot,
            """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"write":{"enabled":true}}}""",
        )

        val deniedAgent = provisionGatedAgent(fixture, boot, principal, config, "agt-denied", approvalTimeoutMillis = 60_000)
        runBlocking {
            fixture.runtime.supervisor.submit(deniedAgent, principal.userId!!, "req-denied", "needs approval")
            fixture.store.put(
                "input", "req-denied",
                jsonOf(
                    "id" to "req-denied", "agent_id" to deniedAgent, "text" to "needs approval",
                    "mode" to "queued", "state" to "delivered", "run_status" to "RUNNING",
                    "agent_version" to fixture.store.get("agent", deniedAgent)!!.data.str("agent_version"),
                    "runtime_schema_version" to fixture.store.get("agent", deniedAgent)!!.data.int("runtime_schema_version"),
                    "tool_manifest_hash" to fixture.store.get("agent", deniedAgent)!!.data.str("tool_manifest_hash"),
                ),
                boot.org, boot.project,
            )
            fixture.runtime.drainOnce()
            assertEquals("WAITING", fixture.runtime.supervisor.status(deniedAgent, principal.userId!!, "req-denied")?.status)
            fixture.runtime.supervisor.decide(deniedAgent, principal.userId!!, "req-denied", Decision("deny-1", false))
            assertEquals("DENIED", fixture.runtime.supervisor.status(deniedAgent, principal.userId!!, "req-denied")?.status)
            fixture.runtime.changeConfig(principal, boot.project, deniedAgent, incompatible.str("id")!!)
        }
        assertEquals(incompatible.str("id"), fixture.store.get("agent", deniedAgent)!!.data.str("config_id"))

        val timedAgent = provisionGatedAgent(fixture, boot, principal, config, "agt-timeout", approvalTimeoutMillis = 80)
        runBlocking {
            fixture.runtime.supervisor.submit(timedAgent, principal.userId!!, "req-timeout", "wait too long")
            fixture.store.put(
                "input", "req-timeout",
                jsonOf(
                    "id" to "req-timeout", "agent_id" to timedAgent, "text" to "wait too long",
                    "mode" to "queued", "state" to "delivered", "run_status" to "RUNNING",
                    "agent_version" to fixture.store.get("agent", timedAgent)!!.data.str("agent_version"),
                    "runtime_schema_version" to fixture.store.get("agent", timedAgent)!!.data.int("runtime_schema_version"),
                    "tool_manifest_hash" to fixture.store.get("agent", timedAgent)!!.data.str("tool_manifest_hash"),
                ),
                boot.org, boot.project,
            )
            fixture.runtime.drainOnce()
            assertEquals("WAITING", fixture.runtime.supervisor.status(timedAgent, principal.userId!!, "req-timeout")?.status)
            delay(160)
            fixture.runtime.drainOnce()
            assertEquals("TIMED_OUT", fixture.runtime.supervisor.status(timedAgent, principal.userId!!, "req-timeout")?.status)
            fixture.runtime.changeConfig(principal, boot.project, timedAgent, incompatible.str("id")!!)
        }
        assertEquals(incompatible.str("id"), fixture.store.get("agent", timedAgent)!!.data.str("config_id"))

        fixture.close()
    }

    @Test fun reconciledUnknownDoesNotBlockConfigChange() = testApplication {
        val dir = Files.createTempDirectory("part-d-config-unknown")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val model = Model("faux-1", "local", "openai-completions")
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { request, _ ->
            if (request.messages.none { it.role == "toolResult" }) {
                Message.assistant(model, listOf(buildJsonObject {
                    put("type", "toolCall"); put("id", "w1"); put("name", "write")
                    put("arguments", buildJsonObject { put("path", "note.txt"); put("content", "once") })
                }), StopReason.TOOL_USE)
            } else {
                Message.assistant(model, listOf(textBlock("wrote")))
            }
        })
        runtime.containerRunner = { FakeContainerRunner() }
        application { platformApi(service, runtime) }
        val boot = bootstrap()
        val config = createConfig(
            boot,
            """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"write":{"enabled":true,"permission":{"mode":"always_allow"}}}}""",
        )
        val launched = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agents") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"config":"${config.str("id")}"}""")
        }
        val agent = platformJson.parseToJsonElement(launched.bodyAsText()).jsonObject
        val agentId = agent.str("id")!!
        val principal = service.authenticate("Bearer ${boot.token}")
        val incompatible = createConfig(
            boot,
            """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"write":{"enabled":true,"permission":{"mode":"always_allow"}},"run_command":{"enabled":true}}}""",
        )
        runtime.loseWriteReceipt = true
        runBlocking {
            runtime.submit(principal, boot.project, agentId, "req-unknown", "write it", "enqueue")
            runCatching { runtime.drainOnce() }
            assertEquals("UNKNOWN", runtime.supervisor.status(agentId, principal.userId!!, "req-unknown")?.status)
            val blocked = assertFailsWith<PlatformException> {
                runtime.changeConfig(principal, boot.project, agentId, incompatible.str("id")!!)
            }
            assertEquals(409, blocked.status)
            runtime.reconcileUnknown(principal, boot.project, agentId, "req-unknown", "failed", "checked disk")
            assertEquals("UNKNOWN", runtime.supervisor.status(agentId, principal.userId!!, "req-unknown")?.status)
            runtime.changeConfig(principal, boot.project, agentId, incompatible.str("id")!!)
        }
        assertEquals(incompatible.str("id"), store.get("agent", agentId)!!.data.str("config_id"))
        runtime.close()
        store.close()
        dir.toFile().deleteRecursively()
    }

    @Test fun projectScopedOperatorCannotWriteOrgWideSkills() = testApplication {
        val fixture = fixture("part-d-org-skill")
        application { platformApi(fixture.service, fixture.runtime) }
        val boot = bootstrap()
        val admin = fixture.service.authenticate("Bearer ${boot.token}")
        val orgSkill = fixture.service.createSkill(admin, "org-skill", "v1", "org-body", null)
        val scoped = fixture.service.issueOrgKey(admin, "scoped-op", "operator", listOf(boot.project)).str("token")!!
        val createDenied = client.post("/api/v1/orgs/${boot.org}/skills") {
            header(HttpHeaders.Authorization, "Bearer $scoped")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"stolen","description":"nope","body":"nope"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, createDenied.status, createDenied.bodyAsText())
        val updateDenied = client.post("/api/v1/orgs/${boot.org}/skills/${orgSkill.str("id")}") {
            header(HttpHeaders.Authorization, "Bearer $scoped")
            contentType(ContentType.Application.Json)
            setBody("""{"description":"leak","body":"nope"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, updateDenied.status, updateDenied.bodyAsText())
        assertEquals("org-body", fixture.store.get("skill", orgSkill.str("id")!!)!!.data.str("body"))
        val projectSkill = client.post("/api/v1/orgs/${boot.org}/skills") {
            header(HttpHeaders.Authorization, "Bearer $scoped")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"project-skill","description":"ok","body":"ok","project_id":"${boot.project}"}""")
        }
        assertEquals(HttpStatusCode.OK, projectSkill.status, projectSkill.bodyAsText())
        fixture.close()
    }

    @Test fun destroyWorkspaceRemovesBoundContainers() = testApplication {
        val dir = Files.createTempDirectory("part-d-destroy-ctr")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val repoParent = Files.createTempDirectory("part-d-destroy-repo-root")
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
        initRepo(repo)
        val setRepo = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/repo") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"source_repo":"$repo"}""")
        }
        assertEquals(HttpStatusCode.OK, setRepo.status, setRepo.bodyAsText())
        val config = createConfig(boot, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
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
        runBlocking {
            runtime.runCommand(
                store.get("agent", agent.str("id")!!)!!,
                jsonOf("command" to "pwd", "machine_id" to machine.str("id")),
            )
        }
        assertTrue(containers.created.isNotEmpty())
        val containerName = containers.created.last().name
        val destroyed = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agents/${agent.str("id")}/workspace/destroy") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"force":true}""")
        }
        assertEquals(HttpStatusCode.OK, destroyed.status, destroyed.bodyAsText())
        assertTrue(containers.removed.contains(containerName) || containers.removed.any { it.startsWith("ctr-") })
        assertNull(containers.findByName(containerName))
        assertFalse(Files.exists(worktree))
        runtime.close()
        store.close()
        dir.toFile().deleteRecursively()
        repoParent.toFile().deleteRecursively()
    }

    @Test fun deletePoolMachineDoesNotRecreateDestroyedWorktree() = testApplication {
        val dir = Files.createTempDirectory("part-d-delete-no-recreate")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val repoParent = Files.createTempDirectory("part-d-delete-repo-root")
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
        initRepo(repo)
        val setRepo = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/repo") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"source_repo":"$repo"}""")
        }
        assertEquals(HttpStatusCode.OK, setRepo.status, setRepo.bodyAsText())
        val config = createConfig(boot, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
        val launched = client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agents") {
            header(HttpHeaders.Authorization, "Bearer ${boot.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"config":"${config.str("id")}"}""")
        }
        val agentJson = platformJson.parseToJsonElement(launched.bodyAsText()).jsonObject
        val agentId = agentJson.str("id")!!
        val worktree = Path.of(agentJson.str("workspace")!!)
        val principal = service.authenticate("Bearer ${boot.token}")
        val pool = service.createPool(principal, "docker-pool", "docker", dir.resolve("pool").toString())
        val machine = runtime.createPoolMachine(store.get("agent", agentId)!!, pool.str("id"))
        val machineId = machine.str("id")!!
        runBlocking {
            runtime.destroyWorkspace(principal, boot.project, agentId, force = true)
        }
        assertFalse(Files.exists(worktree))
        runtime.deletePoolMachine(store.get("agent", agentId)!!, machineId)
        assertFalse(Files.exists(worktree), "deletePoolMachine recreated a destroyed worktree")
        runtime.close()
        store.close()
        dir.toFile().deleteRecursively()
        repoParent.toFile().deleteRecursively()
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
        runtime.containerRunner = { FakeContainerRunner() }
        return Fixture(dir, store, sessions, service, runtime)
    }

    private fun provisionGatedAgent(
        fixture: Fixture,
        boot: Boot,
        principal: Principal,
        config: JsonObject,
        agentId: String,
        approvalTimeoutMillis: Long,
    ): String {
        val stored = fixture.store.get("config", config.str("id")!!)!!
        val compiled = compileAgentConfig(parseConfigSource(stored.data.str("source")!!, stored.data.str("source_format") ?: "json"))
        val snapshot = snapshotOf(stored.id, compiled)
        val workspace = fixture.dir.resolve(agentId).also { Files.createDirectories(it) }
        fixture.store.put(
            "agent", agentId,
            JsonObject(
                jsonOf(
                    "id" to agentId, "project_id" to boot.project, "config_id" to stored.id,
                    "principal" to (principal.userId ?: principal.id), "state" to "idle",
                    "workspace" to workspace.toString(), "instruction" to compiled.instruction,
                ) + snapshot.toJson(),
            ),
            boot.org, boot.project,
        )
        runBlocking {
            fixture.runtime.supervisor.provision(
                SessionSpec(
                    agentId, principal.userId ?: principal.id, "machine", workspace.toString(), "1",
                    compiled.provider, stored.id, approvalTimeoutMillis = approvalTimeoutMillis,
                ),
            )
        }
        return agentId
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

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.createConfig(boot: Boot, source: String) =
        platformJson.parseToJsonElement(
            client.post("/api/v1/orgs/${boot.org}/projects/${boot.project}/agent-configs") {
                header(HttpHeaders.Authorization, "Bearer ${boot.token}")
                contentType(ContentType.Application.Json)
                setBody("""{"source":${quote(source)},"source_format":"json"}""")
            }.bodyAsText()
        ).jsonObject

    private fun reply() = ModelStream { _, _ ->
        Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
    }

    private fun quote(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun initRepo(repo: Path) {
        git(repo, "init", "-q")
        git(repo, "config", "user.email", "dev@example.com")
        git(repo, "config", "user.name", "dev")
        Files.writeString(repo.resolve("README.md"), "base\n")
        git(repo, "add", ".")
        git(repo, "commit", "-qm", "init")
    }

    private fun git(cwd: Path, vararg args: String) {
        val process = ProcessBuilder(listOf("git", "-C", cwd.toString()) + args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(15, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
    }
}

private fun kotlinx.serialization.json.JsonObject.dataInt(key: String): Int? = int(key)
