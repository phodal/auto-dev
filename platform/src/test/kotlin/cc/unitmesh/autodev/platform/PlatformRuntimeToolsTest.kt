package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.textBlock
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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.json.jsonObject
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlatformRuntimeToolsTest {
    @Test fun backgroundProcessCustomToolQuestionSubagentWebhookAndIntegrations() = testApplication {
        val dir = Files.createTempDirectory("autodev-platform-tools")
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
        suspend fun authed(path: String, body: String) = client.post(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }

        val config = platformJson.parseToJsonElement(
            authed(
                "/api/v1/orgs/$org/projects/$project/agent-configs",
                """{"source":${platformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive("""{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"run_command":{"permission":{"mode":"always_allow"}},"ask_question":{},"create_ticket":{"type":"custom","description":"file a ticket","timeout_seconds":5}},"subagents":{"fork":{"type":"self"}}}"""))},"source_format":"json"}""",
            ).bodyAsText()
        ).jsonObject
        val agent = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${config.str("id")}"}""").bodyAsText()
        ).jsonObject
        val agentRecord = store.get("agent", agent.str("id")!!)!!

        val started = runtime.runCommand(agentRecord, jsonOf("command" to "echo background-ok", "wait_ms" to 0))
        val processId = platformJson.parseToJsonElement(started).jsonObject.str("process_id")!!
        waitUntil(3_000) { runtime.processState(processId).contains("background-ok") }
        assertTrue(runtime.processState(processId).contains("background-ok"))
        assertTrue(runtime.listProcesses(agentRecord).isNotEmpty())
        runtime.watchProcess(processId, "background")
        runtime.stopProcess(processId)

        coroutineScope {
            val question = async { runtime.ask(agentRecord, jsonOf("prompt" to "continue?")) }
            waitUntil(2_000) { store.list("interaction", projectId = project).any { it.data.str("state") == "open" } }
            val interaction = store.list("interaction", projectId = project).first { it.data.str("state") == "open" }
            authed("/api/v1/orgs/$org/projects/$project/interactions/${interaction.id}/resolve", """{"approved":true,"answer":"yes"}""")
            assertEquals("yes", question.await())

            val custom = async { runtime.awaitCustomTool(agentRecord, "create_ticket", jsonOf("title" to "bug"), 5) }
            waitUntil(2_000) { store.list("tool_call", projectId = project).any { it.data.str("state") == "ready" } }
            val call = store.list("tool_call", projectId = project).first { it.data.str("state") == "ready" }
            authed("/api/v1/orgs/$org/projects/$project/tool-calls/${call.id}/result", """{"result":"TICKET-1"}""")
            assertEquals("TICKET-1", custom.await())
        }

        val child = runtime.spawn(agentRecord, compileAgentConfig(parseConfigSource(config.str("source") ?: """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"subagents":{"fork":{"type":"self"}}}""", "json")), "fork", "investigate")
        assertTrue(child.startsWith("agt"))
        runtime.stopAgent(agentRecord, child)

        val received = AtomicReference("")
        val server = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/hook") { exchange ->
            received.set(exchange.requestBody.readBytes().decodeToString())
            exchange.sendResponseHeaders(200, 0)
            exchange.close()
        }
        server.start()
        authed("/api/v1/orgs/$org/projects/$project/webhooks", """{"url":"http://127.0.0.1:${server.address.port}/hook","secret":"s","event_types":["agent_input"]}""")
        runtime.submit(Principal("user", agent.str("principal")!!, org, agent.str("principal"), "owner"), project, agent.str("id")!!, newId("req"), "ping", "queued")
        val maintenance = Maintenance(service, runtime, HttpFetch(true))
        waitUntil(3_000) {
            kotlinx.coroutines.runBlocking { maintenance.runOnce() }
            received.get().contains("agent_input") && store.list("webhook_delivery").any { it.data.str("state") == "delivered" }
        }
        server.stop(0)
        assertTrue(received.get().contains("agent_input"))
        assertTrue(store.list("webhook_delivery").any { it.data.str("state") == "delivered" })

        val scheduleId = runtime.schedule(agentRecord, "later", 0)
        Maintenance(service, runtime, HttpFetch(true)).runOnce(System.currentTimeMillis() + 1_000)
        assertEquals("delivered", store.get("schedule", scheduleId)!!.data.str("state"))

        val integration = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/integrations", """{"name":"slackbot","kind":"slack_thread","settings":{"signing_secret":"slack-secret","profile_id":""}}""").bodyAsText()
        ).jsonObject
        val slackBody = """{"config":"${config.str("id")}","event":{"text":"from slack","user":"U9"}}"""
        val timestamp = (System.currentTimeMillis() / 1000).toString()
        val slack = client.post("/api/v1/orgs/$org/projects/$project/integrations/${integration.str("id")}/events") {
            header("X-Slack-Request-Timestamp", timestamp)
            header("X-Slack-Signature", "v0=" + hmacSha256Hex("slack-secret", "v0:$timestamp:$slackBody"))
            contentType(ContentType.Application.Json)
            setBody(slackBody)
        }
        assertEquals(HttpStatusCode.OK, slack.status)
        assertTrue(slack.bodyAsText().contains("agt"))

        val github = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/integrations", """{"name":"reviews","kind":"github_pr","settings":{"signing_secret":"github-secret"}}""").bodyAsText()
        ).jsonObject
        val githubBody = """{"config":"${config.str("id")}","pull_request":{"title":"Review me"},"sender":{"login":"octo"}}"""
        val gh = client.post("/api/v1/orgs/$org/projects/$project/integrations/${github.str("id")}/events") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header("X-Hub-Signature-256", "sha256=" + hmacSha256Hex("github-secret", githubBody))
            contentType(ContentType.Application.Json)
            setBody(githubBody)
        }
        assertEquals(HttpStatusCode.OK, gh.status)

        runtime.close()
        store.close()
    }
}
