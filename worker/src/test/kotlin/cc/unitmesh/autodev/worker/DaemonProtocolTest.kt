package cc.unitmesh.autodev.worker

import cc.unitmesh.autodev.host.jvm.JvmFileOperations
import cc.unitmesh.autodev.host.jvm.JvmProcessOperations
import cc.unitmesh.autodev.host.jvm.JvmSearchOperations
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DaemonProtocolTest {
    @Test fun daemonMainRequiresTokenAndWorkspace() {
        val workspace = Files.createTempDirectory("autodev-daemon-main")
        val missingToken = runDaemonMain(workspace, token = null)
        assertTrue(missingToken.first != 0)
        assertTrue(missingToken.second.contains("AUTODEV4_MACHINE_TOKEN"))
        val missingWorkspace = runDaemonMain(workspace = null, token = "mdt_fixture")
        assertTrue(missingWorkspace.first != 0)
        assertTrue(missingWorkspace.second.contains("workspace"))
    }

    @Test fun daemonExecutesFileSearchAndProcessJobs() = runBlocking {
        val workspace = Files.createTempDirectory("autodev-daemon")
        val files = JvmFileOperations(workspace)
        val search = JvmSearchOperations(workspace)
        val process = JvmProcessOperations(workspace)
        executeDaemonJob("files.write", buildJsonObject { put("path", "note.txt"); put("content", "daemon-ok") }, files, search, process)
        val read = executeDaemonJob("files.read", buildJsonObject { put("path", "note.txt") }, files, search, process)
        assertEquals("daemon-ok", read["content"]!!.jsonPrimitive.content)
        val listed = executeDaemonJob("search.list", buildJsonObject { put("path", ".") }, files, search, process)
        assertTrue(listed.toString().contains("note.txt"))
        val ran = executeDaemonJob("process.run", buildJsonObject { put("command", "echo shell-ok") }, files, search, process)
        assertTrue(ran["output"]!!.jsonPrimitive.content.contains("shell-ok"))
    }

    @Test fun daemonDialsOutPollsJobsAndPostsResults() = runBlocking {
        val workspace = Files.createTempDirectory("autodev-daemon-outbound")
        val token = "mdt_outbound_fixture"
        val connected = AtomicBoolean(false)
        val results = ConcurrentLinkedQueue<String>()
        val pending = ConcurrentLinkedQueue<String>()
        pending += """{"id":"job1","kind":"files.write","payload":{"path":"from-daemon.txt","content":"outbound-ok"}}"""
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            routing {
                post("/daemon/v1/connect") {
                    assertEquals("Bearer $token", call.request.header("Authorization"))
                    connected.set(true)
                    call.respondText("""{"machine_id":"mch","poll_seconds":1}""", ContentType.Application.Json)
                }
                post("/daemon/v1/poll") {
                    val job = pending.poll()
                    if (job == null) call.respond(HttpStatusCode.NoContent) else call.respondText(job, ContentType.Application.Json)
                }
                post("/daemon/v1/jobs/{id}/result") {
                    results += call.receiveText()
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }
        server.start(wait = false)
        val port = server.engine.resolvedConnectors().single().port
        val daemon = async { runDaemon("http://127.0.0.1:$port", token, workspace, allowShell = false) }
        try {
            val deadline = System.currentTimeMillis() + 8_000
            while (System.currentTimeMillis() < deadline && (results.isEmpty() || !Files.exists(workspace.resolve("from-daemon.txt")))) {
                delay(50)
            }
            assertTrue(connected.get())
            assertEquals("outbound-ok", Files.readString(workspace.resolve("from-daemon.txt")))
            val result = Json.parseToJsonElement(results.first()).jsonObject
            assertEquals("true", result["ok"]!!.jsonPrimitive.content)
        } finally {
            daemon.cancelAndJoin()
            server.stop(100, 1_000)
        }
    }

    @Test fun processCancelAbortsARunningDaemonJob() = runBlocking {
        val workspace = Files.createTempDirectory("autodev-daemon-cancel-job")
        val files = JvmFileOperations(workspace)
        val search = JvmSearchOperations(workspace)
        val process = JvmProcessOperations(workspace)
        val running = ConcurrentHashMap<String, cc.unitmesh.autodev.ai.AbortSignal>()
        val job = async {
            executeDaemonJob(
                "process.run",
                buildJsonObject { put("command", "sleep 20"); put("callId", "c1") },
                files, search, process, running,
            )
        }
        withTimeout(3_000) { while (!running.containsKey("c1")) delay(20) }
        executeDaemonJob("process.cancel", buildJsonObject { put("callId", "c1") }, files, search, process, running)
        val result = withTimeout(5_000) { job.await() }
        assertEquals("false", result["ok"]!!.jsonPrimitive.content)
        assertTrue(!running.containsKey("c1"))
    }

    @Test fun daemonCancelRecordsCancelledInvocation() = runBlocking {
        val workspace = Files.createTempDirectory("autodev-daemon-cancel-record")
        val files = JvmFileOperations(workspace)
        val search = JvmSearchOperations(workspace)
        val process = JvmProcessOperations(workspace)
        val running = ConcurrentHashMap<String, cc.unitmesh.autodev.ai.AbortSignal>()
        val store = cc.unitmesh.autodev.durable.MemoryInvocationStore()
        val job = async {
            executeDaemonJob(
                "process.run",
                buildJsonObject { put("command", "sleep 20"); put("callId", "c-cancel"); put("invocationId", "inv-daemon-cancel") },
                files, search, process, running, store,
            )
        }
        withTimeout(3_000) { while (!running.containsKey("inv-daemon-cancel")) delay(20) }
        executeDaemonJob(
            "process.cancel",
            buildJsonObject { put("callId", "c-cancel"); put("invocationId", "inv-daemon-cancel") },
            files, search, process, running, store,
        )
        withTimeout(5_000) { job.await() }
        assertEquals(cc.unitmesh.autodev.durable.InvocationState.CANCELLED, store.get("inv-daemon-cancel")?.state)
    }

    @Test fun overlappingProcessJobsWithTheSameCallIdCancelIndependently() = runBlocking {
        val workspace = Files.createTempDirectory("autodev-daemon-cancel-unique")
        val files = JvmFileOperations(workspace)
        val search = JvmSearchOperations(workspace)
        val process = JvmProcessOperations(workspace)
        val running = ConcurrentHashMap<String, cc.unitmesh.autodev.ai.AbortSignal>()
        val first = async {
            executeDaemonJob(
                "process.run",
                buildJsonObject { put("command", "sleep 20"); put("callId", "shared"); put("invocationId", "inv-1") },
                files, search, process, running,
            )
        }
        val second = async {
            executeDaemonJob(
                "process.run",
                buildJsonObject { put("command", "sleep 20"); put("callId", "shared"); put("invocationId", "inv-2") },
                files, search, process, running,
            )
        }
        withTimeout(3_000) { while (!running.containsKey("inv-1") || !running.containsKey("inv-2")) delay(20) }
        executeDaemonJob(
            "process.cancel",
            buildJsonObject { put("callId", "shared"); put("invocationId", "inv-1") },
            files, search, process, running,
        )
        val firstResult = withTimeout(5_000) { first.await() }
        assertEquals("false", firstResult["ok"]!!.jsonPrimitive.content)
        assertTrue(second.isActive)
        assertTrue(running.containsKey("inv-2"))
        executeDaemonJob(
            "process.cancel",
            buildJsonObject { put("callId", "shared"); put("invocationId", "inv-2") },
            files, search, process, running,
        )
        val secondResult = withTimeout(5_000) { second.await() }
        assertEquals("false", secondResult["ok"]!!.jsonPrimitive.content)
        assertTrue(running.isEmpty())
    }

    @Test fun daemonPollsCancelWhileProcessIsRunning() = runBlocking {
        val workspace = Files.createTempDirectory("autodev-daemon-cancel-poll")
        val token = "mdt_cancel_fixture"
        val results = ConcurrentLinkedQueue<String>()
        val pending = ConcurrentLinkedQueue<String>()
        pending += """{"id":"job-run","kind":"process.run","payload":{"command":"sleep 20","callId":"c-run"}}"""
        val started = AtomicBoolean(false)
        val cancelOffered = AtomicBoolean(false)
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            routing {
                post("/daemon/v1/connect") {
                    call.respondText("""{"machine_id":"mch","poll_seconds":1}""", ContentType.Application.Json)
                }
                post("/daemon/v1/poll") {
                    val job = pending.poll()
                    if (job == null) call.respond(HttpStatusCode.NoContent) else {
                        started.set(true)
                        call.respondText(job, ContentType.Application.Json)
                    }
                }
                post("/daemon/v1/cancel") {
                    if (started.get() && cancelOffered.compareAndSet(false, true)) {
                        call.respondText(
                            """{"id":"job-cancel","kind":"process.cancel","payload":{"callId":"c-run"}}""",
                            ContentType.Application.Json,
                        )
                    } else call.respond(HttpStatusCode.NoContent)
                }
                post("/daemon/v1/jobs/{id}/result") {
                    results += call.parameters["id"] + ":" + call.receiveText()
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }
        server.start(wait = false)
        val port = server.engine.resolvedConnectors().single().port
        val daemon = async { runDaemon("http://127.0.0.1:$port", token, workspace, allowShell = true) }
        try {
            withTimeout(8_000) {
                while (results.none { it.startsWith("job-run:") }) delay(50)
            }
            val result = results.first { it.startsWith("job-run:") }
            assertTrue(results.any { it.startsWith("job-cancel:") })
            assertTrue(result.contains("\"ok\""))
        } finally {
            daemon.cancelAndJoin()
            server.stop(100, 1_000)
        }
    }

    @Test fun shortFileJobsDoNotPollCancel() = runBlocking {
        val workspace = Files.createTempDirectory("autodev-daemon-no-cancel-poll")
        val token = "mdt_nocancel_fixture"
        val results = ConcurrentLinkedQueue<String>()
        val pending = ConcurrentLinkedQueue<String>()
        pending += """{"id":"job-write","kind":"files.write","payload":{"path":"note.txt","content":"ok"}}"""
        val cancelPolls = java.util.concurrent.atomic.AtomicInteger()
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            routing {
                post("/daemon/v1/connect") {
                    call.respondText("""{"machine_id":"mch","poll_seconds":1}""", ContentType.Application.Json)
                }
                post("/daemon/v1/poll") {
                    val job = pending.poll()
                    if (job == null) call.respond(HttpStatusCode.NoContent) else call.respondText(job, ContentType.Application.Json)
                }
                post("/daemon/v1/cancel") {
                    cancelPolls.incrementAndGet()
                    call.respond(HttpStatusCode.NoContent)
                }
                post("/daemon/v1/jobs/{id}/result") {
                    results += call.receiveText()
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }
        server.start(wait = false)
        val port = server.engine.resolvedConnectors().single().port
        val daemon = async { runDaemon("http://127.0.0.1:$port", token, workspace, allowShell = false) }
        try {
            withTimeout(8_000) { while (results.isEmpty()) delay(20) }
            delay(150)
            assertEquals(0, cancelPolls.get())
            assertEquals("ok", Files.readString(workspace.resolve("note.txt")))
        } finally {
            daemon.cancelAndJoin()
            server.stop(100, 1_000)
        }
    }

    @Test fun cancelAckSurvivesFastProcessExit() = runBlocking {
        val workspace = Files.createTempDirectory("autodev-daemon-cancel-ack")
        val token = "mdt_ack_fixture"
        val results = ConcurrentLinkedQueue<String>()
        val pending = ConcurrentLinkedQueue<String>()
        pending += """{"id":"job-run","kind":"process.run","payload":{"command":"sleep 20","callId":"c-ack"}}"""
        val started = AtomicBoolean(false)
        val cancelOffered = AtomicBoolean(false)
        val ackPosted = AtomicBoolean(false)
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            routing {
                post("/daemon/v1/connect") {
                    call.respondText("""{"machine_id":"mch","poll_seconds":1}""", ContentType.Application.Json)
                }
                post("/daemon/v1/poll") {
                    val job = pending.poll()
                    if (job == null) call.respond(HttpStatusCode.NoContent) else {
                        started.set(true)
                        call.respondText(job, ContentType.Application.Json)
                    }
                }
                post("/daemon/v1/cancel") {
                    if (started.get() && cancelOffered.compareAndSet(false, true)) {
                        call.respondText(
                            """{"id":"job-cancel","kind":"process.cancel","payload":{"callId":"c-ack"}}""",
                            ContentType.Application.Json,
                        )
                    } else call.respond(HttpStatusCode.NoContent)
                }
                post("/daemon/v1/jobs/{id}/result") {
                    if (call.parameters["id"] == "job-cancel") {
                        delay(300)
                        ackPosted.set(true)
                    }
                    results += call.parameters["id"] + ":" + call.receiveText()
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }
        server.start(wait = false)
        val port = server.engine.resolvedConnectors().single().port
        val daemon = async { runDaemon("http://127.0.0.1:$port", token, workspace, allowShell = true) }
        try {
            withTimeout(8_000) { while (!ackPosted.get()) delay(20) }
            assertTrue(results.any { it.startsWith("job-cancel:") })
        } finally {
            daemon.cancelAndJoin()
            server.stop(100, 1_000)
        }
    }
}

private fun runDaemonMain(workspace: Path?, token: String?): Pair<Int, String> {
    val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
    val command = mutableListOf(java, "-cp", System.getProperty("java.class.path"), "cc.unitmesh.autodev.worker.DaemonMainKt")
    if (workspace != null) {
        command += listOf("--workspace", workspace.toString())
    }
    val log = Files.createTempFile("autodev-daemon-main", ".log")
    val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).apply {
        if (token == null) environment().remove("AUTODEV4_MACHINE_TOKEN") else environment()["AUTODEV4_MACHINE_TOKEN"] = token
    }.start()
    val finished = process.waitFor(8, TimeUnit.SECONDS)
    if (!finished) {
        process.destroyForcibly()
        return 124 to "timeout"
    }
    return process.exitValue() to Files.readString(log)
}
