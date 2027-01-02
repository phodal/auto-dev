package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.durable.InvocationState
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PlatformPartBCloseoutTest {
    @Test fun localRunCommandDoesNotInheritSecretEnvironment() {
        withCloseoutRuntime("autodev-proc-env") { fixture ->
            val agent = launchLocalAgent(fixture)
            val record = fixture.store.get("agent", agent.str("id")!!)!!
            val secretName = listOf("HOME", "USER", "CURSOR_AGENT").firstOrNull { name ->
                name !in PROCESS_ENVIRONMENT_ALLOWLIST && !System.getenv(name).isNullOrBlank()
            } ?: System.getenv().entries.firstOrNull { (name, value) ->
                name !in PROCESS_ENVIRONMENT_ALLOWLIST && value.isNotBlank() && !System.getenv("PATH").orEmpty().contains(value)
            }?.key
            assertTrue(secretName != null, "platform process should expose a non-allowlisted environment variable")
            val secretValue = System.getenv(secretName)!!
            val output = runBlocking {
                fixture.runtime.runCommand(
                    record,
                    jsonOf(
                        "command" to "printf 'PATH=%s\\nSECRET=%s\\n' \"\$PATH\" \"\${$secretName-unset}\"",
                        "wait_ms" to 5_000,
                    ),
                )
            }
            assertTrue(output.contains("PATH=") && !output.contains("PATH=\n") && !output.contains("PATH=unset"), output)
            assertTrue(output.contains("SECRET=unset"), output)
            assertTrue(!output.contains("SECRET=$secretValue"), output)
        }
    }

    @Test fun inheritedPipeDoesNotKeepInvocationRunningAfterShellExits() {
        withCloseoutRuntime("autodev-inherited-pipe") { fixture ->
            val agent = launchLocalAgent(fixture)
            val record = fixture.store.get("agent", agent.str("id")!!)!!
            val started = runBlocking {
                fixture.runtime.runCommand(record, jsonOf("command" to "sleep 8 & echo started", "wait_ms" to 0))
            }
            val processId = platformJson.parseToJsonElement(started).jsonObject.str("process_id")!!
            val running = runBlocking { fixture.runtime.invocations.listByAgent(record.id) }
                .single { it.kind == "run_command" }
            runBlocking {
                waitUntil(3_000) {
                    runBlocking {
                        fixture.runtime.invocations.get(running.invocationId)?.state != InvocationState.RUNNING
                    }
                }
            }
            val finished = runBlocking { fixture.runtime.invocations.get(running.invocationId) }!!
            assertTrue(finished.state != InvocationState.RUNNING, finished.state.name)
            assertEquals(InvocationState.COMPLETED, finished.state)
            assertEquals(0, finished.exitCode)
            assertTrue(finished.outputSummary.orEmpty().contains("started"), finished.outputSummary)
            runCatching { fixture.runtime.stopProcess(processId, record) }
        }
    }

    @Test fun stopInheritedPipeCommandFinishesInvocationPromptly() {
        withCloseoutRuntime("autodev-stop-inherited-pipe") { fixture ->
            val agent = launchLocalAgent(fixture)
            val record = fixture.store.get("agent", agent.str("id")!!)!!
            val started = runBlocking {
                fixture.runtime.runCommand(record, jsonOf("command" to "sleep 30 & wait", "wait_ms" to 0))
            }
            val processId = platformJson.parseToJsonElement(started).jsonObject.str("process_id")!!
            val running = runBlocking { fixture.runtime.invocations.listByAgent(record.id) }
                .single { it.kind == "run_command" }
            assertEquals(InvocationState.RUNNING, running.state)
            fixture.runtime.stopProcess(processId, record)
            runBlocking {
                waitUntil(3_000) {
                    runBlocking {
                        fixture.runtime.invocations.get(running.invocationId)?.state != InvocationState.RUNNING
                    }
                }
            }
            val finished = runBlocking { fixture.runtime.invocations.get(running.invocationId) }!!
            assertEquals(InvocationState.CANCELLED, finished.state)
        }
    }

    @Test fun backgroundRunCommandFinishesInvocationAfterProcessExits() {
        withCloseoutRuntime("autodev-bg-invocation") { fixture ->
            val agent = launchLocalAgent(fixture)
            val record = fixture.store.get("agent", agent.str("id")!!)!!
            val started = runBlocking {
                fixture.runtime.runCommand(record, jsonOf("command" to "sleep 0.3; echo background-done", "wait_ms" to 0))
            }
            val processId = platformJson.parseToJsonElement(started).jsonObject.str("process_id")!!
            val running = runBlocking { fixture.runtime.invocations.listByAgent(record.id) }
                .single { it.kind == "run_command" }
            assertEquals(InvocationState.RUNNING, running.state)
            runBlocking {
                withTimeout(5_000) {
                    while (fixture.runtime.processState(processId).contains("\"state\":\"running\"") ||
                        fixture.runtime.processState(processId).contains("\"state\": \"running\"")
                    ) {
                        delay(20)
                    }
                }
                waitUntil(5_000) {
                    runBlocking {
                        fixture.runtime.invocations.get(running.invocationId)?.state != InvocationState.RUNNING
                    }
                }
            }
            val finished = runBlocking { fixture.runtime.invocations.get(running.invocationId) }!!
            assertEquals(InvocationState.COMPLETED, finished.state)
            assertEquals(0, finished.exitCode)
            assertTrue(finished.outputSummary.orEmpty().contains("background-done"), finished.outputSummary)
        }
    }

    @Test fun runCommandStartFailureMarksInvocationFailed() {
        withCloseoutRuntime("autodev-start-fail") { fixture ->
            val workspace = Files.createTempDirectory("autodev-bad-workspace")
            val machineId = "mch-bad-workspace"
            fixture.store.put(
                "machine", machineId,
                jsonOf(
                    "id" to machineId, "name" to "bad-workspace", "source_kind" to "local",
                    "workspace" to workspace.toString(), "lifecycle_state" to "active",
                ),
                fixture.owner.orgId,
            )
            fixture.service.grant(fixture.owner, "machine", machineId, fixture.project)
            val config = fixture.service.createConfig(
                fixture.owner, fixture.project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"machine_sources":[{"machine_name":"bad-workspace"}]}""",
                "json",
            )
            val agent = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "") }
            val record = fixture.store.get("agent", agent.str("id")!!)!!
            workspace.toFile().deleteRecursively()
            Files.writeString(workspace, "not-a-directory")
            assertFailsWith<Exception> {
                runBlocking { fixture.runtime.runCommand(record, jsonOf("command" to "pwd", "wait_ms" to 1_000)) }
            }
            val row = runBlocking { fixture.runtime.invocations.listByAgent(record.id) }.single { it.kind == "run_command" }
            assertEquals(InvocationState.FAILED, row.state)
            Files.deleteIfExists(workspace)
        }
    }

    @Test fun cancelledRunCommandWaitDoesNotLeaveInvocationRunning() {
        withCloseoutRuntime("autodev-cancel-wait") { fixture ->
            val agent = launchLocalAgent(fixture)
            val record = fixture.store.get("agent", agent.str("id")!!)!!
            runBlocking {
                val job = async {
                    fixture.runtime.runCommand(record, jsonOf("command" to "sleep 20", "wait_ms" to 10_000))
                }
                withTimeout(3_000) {
                    while (fixture.runtime.invocations.listByAgent(record.id).none { it.kind == "run_command" }) delay(20)
                }
                job.cancel()
                runCatching { job.await() }.exceptionOrNull().let { failure ->
                    assertTrue(failure is CancellationException || failure?.cause is CancellationException, failure.toString())
                }
            }
            val row = runBlocking { fixture.runtime.invocations.listByAgent(record.id) }.single { it.kind == "run_command" }
            assertTrue(row.state == InvocationState.UNKNOWN || row.state == InvocationState.CANCELLED, row.state.name)
            fixture.runtime.listProcesses(record).forEach { process ->
                runCatching { fixture.runtime.stopProcess(process.str("process_id")!!, record) }
            }
        }
    }

    @Test fun remoteRunCommandReturnsFullOutputAndBoundsInvocationSummary() {
        withCloseoutRuntime("autodev-remote-output") { fixture ->
            val machine = fixture.service.createMachine(fixture.owner, "remote-box")
            val machineId = machine.str("id")!!
            fixture.service.grant(fixture.owner, "machine", machineId, fixture.project)
            fixture.service.machines.heartbeat(machineId)
            val payload = "remote-output-" + "x".repeat(1_200)
            val config = fixture.service.createConfig(
                fixture.owner, fixture.project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"machine_sources":[{"machine_name":"remote-box"}]}""",
                "json",
            )
            val agent = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "") }
            val record = fixture.store.get("agent", agent.str("id")!!)!!
            val result = runBlocking {
                val responder = launch {
                    while (isActive) {
                        fixture.service.machines.heartbeat(machineId)
                        val job = fixture.service.machines.poll(machineId)
                        if (job == null) {
                            delay(10)
                        } else if (job.kind == "process.run") {
                            fixture.service.machines.complete(
                                job.id,
                                jsonOf("ok" to true, "exitCode" to 0, "output" to payload),
                            )
                        } else {
                            fixture.service.machines.complete(job.id, jsonOf("ok" to true))
                        }
                    }
                }
                try {
                    fixture.runtime.runCommand(record, jsonOf("command" to "printf remote", "machine_id" to machineId))
                } finally {
                    responder.cancel()
                }
            }
            val body = platformJson.parseToJsonElement(result).jsonObject
            assertEquals(payload, body.str("output"))
            assertTrue(body.str("output")!!.length > 512)
            val row = runBlocking { fixture.runtime.invocations.listByAgent(record.id) }
                .single { it.kind == "process.run" }
            assertEquals(InvocationState.COMPLETED, row.state)
            assertTrue((row.outputSummary?.length ?: 0) <= 513, row.outputSummary)
            assertTrue(row.outputSummary!!.length < payload.length)
        }
    }

    @Test fun machineSwitchWithoutSourceRepoUsesTargetMachineWorkspace() {
        withCloseoutRuntime("autodev-machine-workspace") { fixture ->
            val firstDir = Files.createTempDirectory("autodev-machine-a")
            val secondDir = Files.createTempDirectory("autodev-machine-b")
            Files.writeString(firstDir.resolve("marker.txt"), "from-a")
            Files.writeString(secondDir.resolve("marker.txt"), "from-b")
            fixture.store.put(
                "machine", "mch-a",
                jsonOf("id" to "mch-a", "name" to "local-a", "source_kind" to "local", "workspace" to firstDir.toString(), "lifecycle_state" to "active"),
                fixture.owner.orgId,
            )
            fixture.store.put(
                "machine", "mch-b",
                jsonOf("id" to "mch-b", "name" to "local-b", "source_kind" to "local", "workspace" to secondDir.toString(), "lifecycle_state" to "active"),
                fixture.owner.orgId,
            )
            fixture.service.grant(fixture.owner, "machine", "mch-a", fixture.project)
            fixture.service.grant(fixture.owner, "machine", "mch-b", fixture.project)
            val config = fixture.service.createConfig(
                fixture.owner, fixture.project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"machine_sources":[{"machine_name":"local-a"},{"machine_name":"local-b"}]}""",
                "json",
            )
            val agent = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "") }
            val record = fixture.store.get("agent", agent.str("id")!!)!!
            val first = runBlocking {
                fixture.runtime.runCommand(record, jsonOf("command" to "pwd && cat marker.txt", "wait_ms" to 5_000))
            }
            assertTrue(first.contains(firstDir.toString()), first)
            assertTrue(first.contains("from-a"), first)
            fixture.runtime.switchMachine(record, "mch-b")
            val switched = fixture.store.get("agent", record.id)!!
            val second = runBlocking {
                fixture.runtime.runCommand(switched, jsonOf("command" to "pwd && cat marker.txt", "wait_ms" to 5_000))
            }
            assertTrue(second.contains(secondDir.toString()), second)
            assertTrue(second.contains("from-b"), second)
            val explicit = runBlocking {
                fixture.runtime.runCommand(switched, jsonOf("command" to "pwd", "machine_id" to "mch-a", "wait_ms" to 5_000))
            }
            assertTrue(explicit.contains(firstDir.toString()), explicit)
            firstDir.toFile().deleteRecursively()
            secondDir.toFile().deleteRecursively()
        }
    }

    private fun launchLocalAgent(fixture: CloseoutFixture): JsonObject {
        val config = fixture.service.createConfig(
            fixture.owner, fixture.project,
            """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"run_command":{"permission":{"mode":"always_allow"}}}}""",
            "json",
        )
        return runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "") }
    }
}

private class CloseoutFixture(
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

private fun withCloseoutRuntime(prefix: String, block: (CloseoutFixture) -> Unit) {
    val dir = Files.createTempDirectory(prefix)
    val store = PlatformStore.open(dir.resolve("platform.db"))
    val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
    val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
    val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { _, _ ->
        Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
    })
    val boot = service.bootstrap("owner@example.com", "password", "acme")
    val owner = service.authenticate("Bearer ${boot.str("token")}")
    try {
        CloseoutFixture(store, sessions, service, runtime, owner, boot.str("project_id")!!).use(block)
    } finally {
        dir.toFile().deleteRecursively()
    }
}
