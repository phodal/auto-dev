package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.host.jvm.supervisor.SessionSpec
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
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlatformCoverageTest {
    @Test fun consoleMcpLiveConfigImagesProcessesSkillsAndChat() = testApplication {
        val dir = Files.createTempDirectory("autodev-platform-coverage")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val seenModels = mutableListOf<String>()
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { request, _ ->
            seenModels += request.model.id
            Message.assistant(request.model, listOf(textBlock("reply-${request.model.id}")))
        })
        application { platformApi(service, runtime) }

        val console = client.get("/console").bodyAsText()
        assertTrue(console.contains("启动 Agent"))
        assertTrue(console.contains("批准第一条"))
        assertTrue(console.contains("登记本机"))
        assertTrue(console.contains("保存密钥"))
        assertTrue(console.contains("工具调用"))

        val boot = platformJson.parseToJsonElement(
            client.post("/api/v1/bootstrap") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"owner@example.com","password":"password","org_name":"acme"}""")
            }.bodyAsText(),
        ).jsonObject
        val token = boot.str("token")!!
        val org = boot.str("org_id")!!
        val project = boot.str("project_id")!!
        suspend fun authed(path: String, body: String? = null) = if (body == null) {
            client.get(path) { header(HttpHeaders.Authorization, "Bearer $token") }
        } else client.post(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }

        val login = client.post("/api/v1/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"email":"owner@example.com","password":"password"}""")
        }
        assertEquals(HttpStatusCode.OK, login.status)
        assertTrue(login.bodyAsText().contains("token"))

        val config1 = platformJson.parseToJsonElement(
            authed(
                "/api/v1/orgs/$org/projects/$project/agent-configs",
                """{"source":${quote("""{"instruction":"first-instruction","model":{"provider_config":"local","name":"faux-1"},"tools":{"run_command":{"permission":{"mode":"always_allow"}},"write_process":{"permission":{"mode":"always_allow"}}},"skills":["review"],"subagents":{"fork":{"type":"self"}}}""")},"source_format":"json"}""",
            ).bodyAsText(),
        ).jsonObject
        val skill = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/skills", """{"name":"review","description":"Review","body":"skill-body-v1"}""").bodyAsText(),
        ).jsonObject
        val launched = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${config1.str("id")}","message":"hello"}""").bodyAsText(),
        ).jsonObject
        val agentId = launched.str("id")!!
        runtime.drainOnce()
        assertTrue(seenModels.contains("faux-1"))

        val mcpLaunch = authed(
            "/mcp",
            """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"launch_agent","arguments":{"project_id":"$project","config":"${config1.str("id")}","message":"from-mcp"}}}""",
        )
        assertEquals(HttpStatusCode.OK, mcpLaunch.status)
        assertTrue(mcpLaunch.bodyAsText().contains("agt"))

        val config2 = platformJson.parseToJsonElement(
            authed(
                "/api/v1/orgs/$org/projects/$project/agent-configs",
                """{"source":${quote("""{"instruction":"second-instruction","model":{"provider_config":"local","name":"faux-2"},"tools":{"run_command":{"permission":{"mode":"always_allow"}}}}""")},"source_format":"json"}""",
            ).bodyAsText(),
        ).jsonObject
        authed("/api/v1/orgs/$org/projects/$project/agents/$agentId/config", """{"config_id":"${config2.str("id")}"}""")
        val caps = runtime.resolve(
            SessionSpec(agentId, boot.str("user_id")!!, "machine", launched.str("workspace")!!, "1", "local", config2.str("id")!!),
        )
        assertEquals("faux-2", caps.model.id)
        assertEquals("second-instruction", caps.systemPrompt)
        caps.close()
        authed("/api/v1/orgs/$org/projects/$project/agents/$agentId/inputs", """{"text":"after-config"}""")
        runtime.drainOnce()
        assertTrue(seenModels.contains("faux-2"))
        val eventsAfterConfig = authed("/api/v1/orgs/$org/projects/$project/agents/$agentId/events").bodyAsText()
        assertTrue(eventsAfterConfig.contains("config_change"))
        assertTrue(eventsAfterConfig.contains("second-instruction"))

        val image = Base64.getEncoder().encodeToString(byteArrayOf(9, 8, 7, 6))
        authed(
            "/api/v1/orgs/$org/projects/$project/agents/$agentId/inputs",
            """{"text":"see image","attachments":[{"name":"shot.png","content_type":"image/png","content_base64":"$image"}]}""",
        )
        runtime.drainOnce()
        val imageEvents = authed("/api/v1/orgs/$org/projects/$project/agents/$agentId/events").bodyAsText()
        assertTrue(imageEvents.contains("data:image/png;base64,$image"))
        assertTrue(imageEvents.contains("shot.png"))

        val agentRecord = store.get("agent", agentId)!!
        val started = runtime.runCommand(agentRecord, jsonOf("command" to "cat", "wait_ms" to 0))
        val processId = platformJson.parseToJsonElement(started).jsonObject.str("process_id")!!
        runtime.writeProcess(processId, "stdin-ok\n")
        waitUntil(3_000) { runtime.processState(processId).contains("stdin-ok") }
        assertTrue(runtime.processState(processId).contains("stdin-ok"))
        runtime.stopProcess(processId)

        val compiled = compileAgentConfig(parseConfigSource(store.get("config", config1.str("id")!!)!!.data.str("source")!!, "json"))
        assertEquals("skill-body-v1", runtime.loadSkill(agentRecord, compiled, "review"))
        assertTrue(skill.str("id")!!.isNotBlank())

        val child = runtime.spawn(agentRecord, compiled, "fork", "investigate")
        runtime.messageAgent(agentRecord, child, "please continue")
        val childView = runtime.readAgent(agentRecord, child)
        assertTrue(childView.contains("\"status\""))
        assertTrue(childView.contains("\"cost\""))
        assertTrue(!childView.contains("event_kind"))
        runtime.stopAgent(agentRecord, child)

        runtime.close()
        store.close()
    }

    @Test fun webhookRetriesAndMaintenanceMarksOfflineMachines() = testApplication {
        val dir = Files.createTempDirectory("autodev-platform-retry")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { request, _ ->
            Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
        })
        application { platformApi(service, runtime) }
        val boot = platformJson.parseToJsonElement(
            client.post("/api/v1/bootstrap") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"owner@example.com","password":"password","org_name":"acme"}""")
            }.bodyAsText(),
        ).jsonObject
        val token = boot.str("token")!!
        val org = boot.str("org_id")!!
        val project = boot.str("project_id")!!
        suspend fun authed(path: String, body: String) = client.post(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }

        val attempts = AtomicInteger()
        val signature = AtomicReference("")
        val server = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/hook") { exchange ->
            signature.set(exchange.requestHeaders.getFirst("Webhook-Signature").orEmpty())
            val n = attempts.incrementAndGet()
            exchange.sendResponseHeaders(if (n == 1) 500 else 200, 0)
            exchange.close()
        }
        server.start()
        val config = platformJson.parseToJsonElement(
            authed(
                "/api/v1/orgs/$org/projects/$project/agent-configs",
                """{"source":${quote("""{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")},"source_format":"json"}""",
            ).bodyAsText(),
        ).jsonObject
        val agent = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${config.str("id")}"}""").bodyAsText(),
        ).jsonObject
        authed("/api/v1/orgs/$org/projects/$project/webhooks", """{"url":"http://127.0.0.1:${server.address.port}/hook","secret":"hook-secret","event_types":["agent_input"]}""")
        runtime.submit(Principal("user", agent.str("principal")!!, org, agent.str("principal"), "owner"), project, agent.str("id")!!, newId("req"), "ping", "queued")
        Maintenance(service, runtime, HttpFetch(true)).runOnce()
        delay(20)
        Maintenance(service, runtime, HttpFetch(true)).runOnce()
        delay(20)
        Maintenance(service, runtime, HttpFetch(true)).runOnce()
        server.stop(0)
        assertTrue(attempts.get() >= 2)
        assertTrue(signature.get().isNotBlank())
        assertTrue(store.list("webhook_delivery").any { it.data.str("state") == "delivered" && (it.data.int("attempts") ?: 0) >= 2 })

        val machine = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/machines", """{"name":"laptop"}""").bodyAsText()).jsonObject
        client.post("/daemon/v1/connect") { header(HttpHeaders.Authorization, "Bearer ${machine.str("token")}") }
        Maintenance(service, runtime, HttpFetch(true)).runOnce(System.currentTimeMillis() + 31_000)
        assertEquals("offline", store.get("machine", machine.str("id")!!)!!.data.str("connection_state"))

        runtime.close()
        store.close()
    }

    @Test fun cliChatAgainstLocalServer() {
        val dir = Files.createTempDirectory("autodev-platform-chat")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { _, _ ->
            Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("chat-reply")))
        })
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { platformApi(service, runtime) }
        server.start(wait = false)
        val port = kotlinx.coroutines.runBlocking { server.engine.resolvedConnectors().single().port }
        val previousHome = System.getProperty("user.home")
        val previousIn = System.`in`
        val previousOut = System.out
        val captured = ByteArrayOutputStream()
        try {
            System.setProperty("user.home", dir.toString())
            kotlinx.coroutines.runBlocking {
                coverageBootstrap(port)
                platformCli(listOf("login", "http://127.0.0.1:$port", "owner@example.com", "password"))
                val agentFile = dir.resolve("agent.json")
                Files.writeString(agentFile, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
                platformCli(listOf("launch", agentFile.toString(), "hi"))
                runtime.drainOnce()
                val agentId = store.list("agent").single().id
                System.setIn(ByteArrayInputStream("follow-up\n\n".toByteArray()))
                System.setOut(PrintStream(captured, true))
                platformCli(listOf("chat", agentId))
                runtime.drainOnce()
            }
            val output = captured.toString()
            assertTrue(store.list("input").any { it.data.str("text") == "follow-up" })
            assertTrue(output.contains("follow-up"))
        } finally {
            System.setIn(previousIn)
            System.setOut(previousOut)
            System.setProperty("user.home", previousHome)
            server.stop(100, 1_000)
            runtime.close()
            store.close()
        }
    }
}

private fun quote(value: String) = platformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive(value))

private suspend fun coverageBootstrap(port: Int) {
    val client = io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO)
    client.post("http://127.0.0.1:$port/api/v1/bootstrap") {
        contentType(ContentType.Application.Json)
        setBody("""{"email":"owner@example.com","password":"password","org_name":"acme"}""")
    }
    client.close()
}
