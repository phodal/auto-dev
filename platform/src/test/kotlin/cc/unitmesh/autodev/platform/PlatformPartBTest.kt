package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlatformPartBTest {
    @Test fun slowSseClientDoesNotBlockFastClientAndLastEventIdResumes() = runBlocking {
        val dir = Files.createTempDirectory("autodev-platform-sse")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { _, _ ->
            Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
        })
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            platformApi(service, runtime, sseQueueCapacity = 8)
        }
        server.start(wait = false)
        val port = server.engine.resolvedConnectors().single().port
        val client = io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO) { expectSuccess = false }
        try {
            val boot = platformJson.parseToJsonElement(
                client.post("http://127.0.0.1:$port/api/v1/bootstrap") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"email":"owner@example.com","password":"password","org_name":"acme"}""")
                }.bodyAsText()
            ).jsonObject
            val token = boot.str("token")!!
            val org = boot.str("org_id")!!
            val project = boot.str("project_id")!!
            val configId = platformJson.parseToJsonElement(
                client.post("http://127.0.0.1:$port/api/v1/orgs/$org/projects/$project/agent-configs") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"source":"{\"instruction\":\"help\",\"model\":{\"provider_config\":\"local\",\"name\":\"faux-1\"}}","source_format":"json"}""")
                }.bodyAsText()
            ).jsonObject.str("id")!!
            val agentId = platformJson.parseToJsonElement(
                client.post("http://127.0.0.1:$port/api/v1/orgs/$org/projects/$project/agents") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"config":"$configId","message":"hello"}""")
                }.bodyAsText()
            ).jsonObject.str("id")!!
            val streamPath = "/api/v1/orgs/$org/projects/$project/agents/$agentId/events/stream"
            val slow = Socket("127.0.0.1", port)
            slow.soTimeout = 1_000
            slow.getOutputStream().write(
                ("GET $streamPath HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer $token\r\nAccept: text/event-stream\r\n\r\n").toByteArray()
            )
            slow.getOutputStream().flush()
            delay(100)
            val started = System.nanoTime()
            val fastTicks = mutableListOf<String>()
            coroutineScope {
                val fast = async {
                    client.prepareGet("http://127.0.0.1:$port$streamPath") {
                        header(HttpHeaders.Authorization, "Bearer $token")
                    }.execute { response ->
                        val channel = response.bodyAsChannel()
                        withTimeout(5_000) {
                            while (fastTicks.size < 24) {
                                val line = channel.readUTF8Line() ?: break
                                if (line.startsWith("data:") && line.contains("tick")) fastTicks += line
                            }
                        }
                    }
                }
                delay(100)
                repeat(24) { index ->
                    runtime.event(project, agentId, "tick", jsonOf("n" to index))
                    delay(40)
                }
                fast.await()
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(fastTicks.size >= 24, "fast client received ${fastTicks.size}")
            assertTrue(elapsedMs < 4_000, "slow client blocked the fast client for ${elapsedMs}ms")
            repeat(300) { index -> runtime.event(project, agentId, "burst", jsonOf("n" to index)) }
            delay(300)
            val slowSeen = StringBuilder()
            val input = slow.getInputStream()
            val deadline = System.currentTimeMillis() + 5_000
            val buffer = ByteArray(4096)
            while (System.currentTimeMillis() < deadline &&
                !slowSeen.contains("overflow") && !slowSeen.contains("gap") && !slowSeen.contains("resync")
            ) {
                val read = try {
                    withContext(Dispatchers.IO) { input.read(buffer) }
                } catch (_: java.net.SocketTimeoutException) {
                    -2
                }
                if (read == -1) break
                if (read > 0) slowSeen.append(String(buffer, 0, read))
            }
            assertTrue(
                slowSeen.contains("overflow") || slowSeen.contains("gap") || slowSeen.contains("resync"),
                "slow client saw: ${slowSeen.toString().take(500)}",
            )

            var resumeFrom = 0L
            while (true) {
                val page = store.events(agentId, resumeFrom)
                if (page.isEmpty()) break
                resumeFrom = page.last().first
            }
            runtime.event(project, agentId, "after-resume", jsonOf("ok" to true))
            val resumed = client.prepareGet("http://127.0.0.1:$port$streamPath") {
                header(HttpHeaders.Authorization, "Bearer $token")
                header("Last-Event-ID", resumeFrom.toString())
            }.execute { response ->
                val channel = response.bodyAsChannel()
                val seen = mutableListOf<String>()
                runCatching {
                    withTimeout(3_000) {
                        while (seen.none { it.contains("after-resume") }) {
                            val line = channel.readUTF8Line() ?: break
                            seen += line
                        }
                    }
                }.getOrThrow()
                seen
            }
            assertTrue(resumeFrom > 0, "resumeFrom=$resumeFrom")
            assertTrue(resumed.any { it.contains("after-resume") }, "resumeFrom=$resumeFrom lines=$resumed")
            assertTrue(resumed.none { it.contains("\"sequence\":$resumeFrom") || it.contains("\"sequence\": ${resumeFrom}") }, resumed.toString())
            assertTrue(resumed.any { it.contains("\"sequence\":${resumeFrom + 1}") || it.contains("\"sequence\": ${resumeFrom + 1}") }, resumed.toString())
            slow.close()
        } finally {
            client.close()
            server.stop(100, 500)
            runtime.close()
            store.close()
            sessions.close()
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun twoSessionsUseIndependentWorktreesAndDirtyDestroyIsProtected() = testApplication {
        val dir = Files.createTempDirectory("autodev-platform-worktree")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { _, _ ->
            Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
        })
        application { platformApi(service, runtime) }
        val boot = platformJson.parseToJsonElement(
            client.post("/api/v1/bootstrap") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"owner@example.com","password":"password","org_name":"acme"}""")
            }.bodyAsText()
        ).jsonObject
        val token = boot.str("token")!!
        val org = boot.str("org_id")!!
        val project = boot.str("project_id")!!
        val repo = Files.createTempDirectory("autodev-platform-repo")
        git(repo, "init", "-q")
        git(repo, "config", "user.email", "dev@example.com")
        git(repo, "config", "user.name", "dev")
        Files.writeString(repo.resolve("README.md"), "base\n")
        git(repo, "add", ".")
        git(repo, "commit", "-qm", "init")
        val setRepo = client.post("/api/v1/orgs/$org/projects/$project/repo") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"source_repo":"$repo"}""")
        }
        assertEquals(HttpStatusCode.OK, setRepo.status, setRepo.bodyAsText())
        val configId = platformJson.parseToJsonElement(
            client.post("/api/v1/orgs/$org/projects/$project/agent-configs") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"source":"{\"instruction\":\"help\",\"model\":{\"provider_config\":\"local\",\"name\":\"faux-1\"}}","source_format":"json"}""")
            }.bodyAsText()
        ).jsonObject.str("id")!!
        suspend fun launch() = platformJson.parseToJsonElement(
            client.post("/api/v1/orgs/$org/projects/$project/agents") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"config":"$configId","message":"hello"}""")
            }.bodyAsText()
        ).jsonObject
        val first = launch()
        val second = launch()
        val firstPath = java.nio.file.Path.of(first.str("workspace")!!)
        val secondPath = java.nio.file.Path.of(second.str("workspace")!!)
        assertTrue(firstPath != secondPath)
        Files.writeString(firstPath.resolve("only-a.txt"), "from-a")
        Files.writeString(secondPath.resolve("only-b.txt"), "from-b")
        assertTrue(Files.exists(firstPath.resolve("only-a.txt")))
        assertFalse(Files.exists(firstPath.resolve("only-b.txt")))
        assertTrue(Files.exists(secondPath.resolve("only-b.txt")))
        assertFalse(Files.exists(secondPath.resolve("only-a.txt")))
        val dirty = client.get("/api/v1/orgs/$org/projects/$project/agents/${first.str("id")}/workspace") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertTrue(dirty.bodyAsText().contains("\"dirty\":true"), dirty.bodyAsText())
        val destroy = client.post("/api/v1/orgs/$org/projects/$project/agents/${first.str("id")}/workspace/destroy") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertEquals(HttpStatusCode.Conflict, destroy.status, destroy.bodyAsText())
        assertTrue(Files.exists(firstPath.resolve("only-a.txt")))
        val forced = client.post("/api/v1/orgs/$org/projects/$project/agents/${first.str("id")}/workspace/destroy") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"force":true}""")
        }
        assertEquals(HttpStatusCode.OK, forced.status, forced.bodyAsText())
        runtime.close()
        store.close()
        repo.toFile().deleteRecursively()
        dir.toFile().deleteRecursively()
    }

    private fun git(cwd: java.nio.file.Path, vararg args: String) {
        val process = ProcessBuilder(listOf("git", "-C", cwd.toString()) + args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(15, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
    }
}
