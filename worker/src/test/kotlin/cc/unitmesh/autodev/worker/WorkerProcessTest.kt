package cc.unitmesh.autodev.worker

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.host.ExecutionBinding
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Real HTTP sockets and a standalone JVM, with cleanup limited to this test's processes. */
class WorkerProcessTest {
    private suspend fun fixture(allowShell: Boolean = false, block: suspend (RunningWorker) -> Unit) {
        val directory = Files.createTempDirectory("autodev-worker-process-")
        val log = directory.resolve("worker.log")
        val token = "worker-fixture-${java.util.UUID.randomUUID()}"
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val command = mutableListOf(
            java, "-cp", System.getProperty("java.class.path"), "cc.unitmesh.autodev.worker.WorkerMainKt",
            "--workspace", directory.toString(),
            "--state-dir", directory.resolve("state").toString(),
        )
        if (allowShell) command.add("--allow-shell")
        val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).apply {
            environment()["AUTODEV4_WORKER_TOKEN"] = token
        }.start()
        try {
            val port = withTimeout(15_000) {
                var result: Int? = null
                while (result == null) {
                    check(process.isAlive) { "Worker exited: ${Files.readString(log)}" }
                    result = Files.readAllLines(log).firstOrNull { it.startsWith("AUTODEV4_WORKER_READY ") }
                        ?.substringAfterLast(' ')?.toInt()
                    if (result == null) delay(25)
                }
                result
            }
            defaultWorkerClient().use { client ->
                val worker = RunningWorker(directory, "http://127.0.0.1:$port", token, client, process)
                block(worker)
            }
            assertFalse(Files.readString(log).contains(token), "Worker log exposed its token")
        } finally {
            process.destroy()
            withContext(Dispatchers.IO) {
                if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            }
            directory.toFile().deleteRecursively()
        }
    }

    private class RunningWorker(
        val root: Path, val url: String, val token: String, val client: io.ktor.client.HttpClient, val process: Process,
    ) {
        val env = RemoteExecutionEnv("worker", url, client, token)
        suspend fun marker(name: String) = withTimeout(5_000) {
            while (Files.notExists(root.resolve(name))) delay(10)
        }
    }

    @Test fun standaloneWorkerRequiresTokenBeforeParsingAnyEndpoint() = runBlocking {
        fixture { worker ->
            worker.client.config { expectSuccess = false }.use { plain ->
                assertEquals(HttpStatusCode.Unauthorized, plain.get("${worker.url}/v1/health").status)
                assertEquals(HttpStatusCode.Unauthorized, plain.post("${worker.url}/v1/process/run") {
                    header(HttpHeaders.Authorization, "Bearer wrong")
                    contentType(ContentType.Application.Json)
                    setBody("not-json")
                }.status)
                assertEquals(HttpStatusCode.Unauthorized, plain.post("${worker.url}/v1/files/write") {
                    contentType(ContentType.Application.Json)
                    setBody("not-json")
                }.status)
                assertEquals(HttpStatusCode.OK, plain.get("${worker.url}/v1/health") {
                    header(HttpHeaders.Authorization, "Bearer ${worker.token}")
                }.status)
            }
            val context = OperationContext("write", AbortSignal())
            worker.env.files.write("note.txt", "remote", null, context)
            assertEquals("remote", worker.env.files.read("note.txt", context))
            assertFails { worker.env.process.run("echo forbidden > forbidden.txt", null, context) {} }
            assertTrue(Files.notExists(worker.root.resolve("forbidden.txt")))
        }
    }

    @Test fun factoryAuthenticatesAgainstTheStandaloneWorker() = runBlocking {
        fixture { worker ->
            val binding = ExecutionBinding("principal", "session", "worker", worker.root.toString())
            val env = RemoteExecutionEnvFactory(mapOf("worker" to worker.url), worker.client, mapOf("worker" to worker.token)).create(binding)
            assertEquals("worker", env.target)
            assertFails { RemoteExecutionEnvFactory(mapOf("worker" to worker.url), worker.client).create(binding) }
        }
    }

    @Test fun remoteCallsRecordSessionAndAgentIds() = runBlocking {
        fixture { worker ->
            val env = RemoteExecutionEnv("worker", worker.url, worker.client, worker.token, "sess-remote", "agt-remote")
            env.files.write("session.txt", "ok", null, OperationContext("write-session", AbortSignal()))
            val listed = worker.client.get("${worker.url}/v1/invocations?sessionId=sess-remote") {
                header(HttpHeaders.Authorization, "Bearer ${worker.token}")
            }
            assertEquals(HttpStatusCode.OK, listed.status, listed.bodyAsText())
            assertTrue(listed.bodyAsText().contains("sess-remote"), listed.bodyAsText())
            assertTrue(listed.bodyAsText().contains("agt-remote"), listed.bodyAsText())
        }
    }

    @Test fun remoteProcessRecordsSessionAndAgentIds() = runBlocking {
        fixture(allowShell = true) { worker ->
            val env = RemoteExecutionEnv("worker", worker.url, worker.client, worker.token, "sess-proc", "agt-proc")
            env.process.run("echo recorded", 5.0, OperationContext("run-session", AbortSignal())) {}
            val listed = worker.client.get("${worker.url}/v1/invocations?sessionId=sess-proc") {
                header(HttpHeaders.Authorization, "Bearer ${worker.token}")
            }
            assertEquals(HttpStatusCode.OK, listed.status, listed.bodyAsText())
            assertTrue(listed.bodyAsText().contains("sess-proc"), listed.bodyAsText())
            assertTrue(listed.bodyAsText().contains("agt-proc"), listed.bodyAsText())
            assertTrue(listed.bodyAsText().contains("process.run"), listed.bodyAsText())
        }
    }

    @Test fun cancellingTheHostCoroutineStopsTheRemoteShellAndItsChild() = runBlocking {
        fixture(allowShell = true) { worker ->
            val invocation = async {
                worker.env.process.run(
                    "echo started > started; sleep 2; echo escaped > escaped", null,
                    OperationContext("cancel-coroutine", AbortSignal()),
                ) {}
            }
            worker.marker("started")
            invocation.cancelAndJoin()
            delay(2_200)
            assertTrue(Files.notExists(worker.root.resolve("escaped")), "Remote process survived host cancellation")
            val text = StringBuilder()
            assertEquals(0, worker.env.process.run("echo reusable", null, OperationContext("next", AbortSignal())) { text.append(it) })
            assertTrue(text.contains("reusable"))
        }
    }

    @Test fun abortSignalStopsTheRemoteShell() = runBlocking {
        fixture(allowShell = true) { worker ->
            val signal = AbortSignal()
            val invocation = async {
                runCatching {
                    worker.env.process.run("echo started > started; sleep 2; echo late > late", null, OperationContext("signal", signal)) {}
                }
            }
            worker.marker("started")
            signal.abort()
            withTimeout(5_000) { assertTrue(invocation.await().isFailure) }
            delay(2_200)
            assertTrue(Files.notExists(worker.root.resolve("late")))
        }
    }

    @Test fun timeoutStopsTheCommandBeforeItsDelayedEffect() = runBlocking {
        fixture(allowShell = true) { worker ->
            assertFails {
                worker.env.process.run("sleep 2; echo late > late", 0.1, OperationContext("timeout", AbortSignal())) {}
            }
            delay(2_200)
            assertTrue(Files.notExists(worker.root.resolve("late")))
        }
    }

    @Test fun duplicateLiveInvocationIsRejectedAndCannotHideTheFirstCancellationTarget() = runBlocking {
        fixture(allowShell = true) { worker ->
            val running = async {
                runCatching {
                    worker.client.post("${worker.url}/v1/process/run") {
                        header(HttpHeaders.Authorization, "Bearer ${worker.token}")
                        contentType(ContentType.Application.Json)
                        setBody(ProcessRequest("echo \$\$ > pid.tmp && mv pid.tmp started && sleep 60 && echo late > late", callId = "call", invocationId = "id"))
                    }
                }
            }
            worker.marker("started")
            val shell = ProcessHandle.of(Files.readString(worker.root.resolve("started")).trim().toLong()).orElseThrow()
            assertTrue(shell.isAlive, "Shell exited before cancel")
            worker.client.config { expectSuccess = false }.use { plain ->
                assertEquals(HttpStatusCode.Conflict, plain.post("${worker.url}/v1/process/run") {
                    header(HttpHeaders.Authorization, "Bearer ${worker.token}")
                    contentType(ContentType.Application.Json)
                    setBody(ProcessRequest("echo duplicate > duplicate", callId = "call", invocationId = "id"))
                }.status)
            }
            val cancel = worker.client.post("${worker.url}/v1/process/cancel") {
                header(HttpHeaders.Authorization, "Bearer ${worker.token}")
                contentType(ContentType.Application.Json)
                setBody(CancelRequest("call", "id"))
            }
            assertEquals(HttpStatusCode.NoContent, cancel.status)
            withTimeout(5_000) { assertTrue(running.await().isFailure) }
            withTimeout(5_000) { while (shell.isAlive) delay(10) }
            assertTrue(Files.notExists(worker.root.resolve("late")))
            assertTrue(Files.notExists(worker.root.resolve("duplicate")))
        }
    }

    @Test fun disconnectedWorkerDoesNotFallBackToTheLocalWorkspace() = runBlocking {
        fixture { worker ->
            Files.writeString(worker.root.resolve("note"), "remote")
            assertEquals("remote", worker.env.files.read("note", OperationContext("before", AbortSignal())))
            worker.process.destroyForcibly()
            withContext(Dispatchers.IO) { assertTrue(worker.process.waitFor(5, TimeUnit.SECONDS)) }
            assertFails { worker.env.files.read("note", OperationContext("after", AbortSignal())) }
        }
    }
}
