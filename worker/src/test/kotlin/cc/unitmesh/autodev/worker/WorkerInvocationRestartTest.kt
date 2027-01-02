package cc.unitmesh.autodev.worker

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WorkerInvocationRestartTest {
    @Test fun restartMakesAnInFlightInvocationExplicitlyUnknown() = runBlocking {
        val directory = Files.createTempDirectory("autodev-worker-invocation-")
        val state = directory.resolve("state")
        val token = "worker-restart-${java.util.UUID.randomUUID()}"
        val first = startWorker(directory, state, token, allowShell = true)
        try {
            defaultWorkerClient().use { client ->
                val running = async {
                    runCatching {
                        client.post("${first.url}/v1/process/run") {
                            header(HttpHeaders.Authorization, "Bearer $token")
                            contentType(ContentType.Application.Json)
                            setBody(
                                ProcessRequest(
                                    "echo started > started; sleep 30",
                                    callId = "call-restart",
                                    invocationId = "inv-restart",
                                    sessionId = "sess-restart",
                                    agentId = "agt-restart",
                                )
                            )
                        }
                    }
                }
                withTimeout(5_000) {
                    while (Files.notExists(directory.resolve("started"))) delay(20)
                }
                val live = client.get("${first.url}/v1/invocations/inv-restart") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
                assertEquals(HttpStatusCode.OK, live.status, live.bodyAsText())
                assertEquals("RUNNING", json(live.bodyAsText()).jsonObject["state"]!!.jsonPrimitive.content)
                first.process.destroyForcibly()
                withContext(Dispatchers.IO) { first.process.waitFor(5, TimeUnit.SECONDS) }
                running.cancel()
            }
        } finally {
            if (first.process.isAlive) first.process.destroyForcibly()
        }

        val second = startWorker(directory, state, token, allowShell = true)
        try {
            defaultWorkerClient().use { client ->
                val queried = client.get("${second.url}/v1/invocations/inv-restart") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
                assertEquals(HttpStatusCode.OK, queried.status, queried.bodyAsText())
                val body = json(queried.bodyAsText()).jsonObject
                assertEquals("UNKNOWN", body["state"]!!.jsonPrimitive.content)
                assertEquals("sess-restart", body["sessionId"]!!.jsonPrimitive.content)
                val bySession = client.get("${second.url}/v1/invocations?sessionId=sess-restart") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
                assertTrue(bySession.bodyAsText().contains("inv-restart"))
                val byAgent = client.get("${second.url}/v1/invocations?agentId=agt-restart") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                }
                assertTrue(byAgent.bodyAsText().contains("UNKNOWN"))
            }
        } finally {
            second.process.destroy()
            withContext(Dispatchers.IO) {
                if (!second.process.waitFor(5, TimeUnit.SECONDS)) second.process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            }
            directory.toFile().deleteRecursively()
        }
    }

    private suspend fun startWorker(workspace: Path, state: Path, token: String, allowShell: Boolean): Running {
        val log = workspace.resolve("worker-${System.nanoTime()}.log")
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val command = mutableListOf(
            java, "-cp", System.getProperty("java.class.path"), "cc.unitmesh.autodev.worker.WorkerMainKt",
            "--workspace", workspace.toString(),
            "--state-dir", state.toString(),
        )
        if (allowShell) command.add("--allow-shell")
        val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).apply {
            environment()["AUTODEV4_WORKER_TOKEN"] = token
        }.start()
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
        return Running("http://127.0.0.1:$port", process)
    }

    private class Running(val url: String, val process: Process)

    private fun json(text: String) = Json.parseToJsonElement(text)
}
