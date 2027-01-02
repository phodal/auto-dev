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
import kotlinx.coroutines.delay
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlatformApiTest {
    @Test fun bootstrapLaunchApproveAndCustomToolRoundTrip() = testApplication {
        val dir = Files.createTempDirectory("autodev-platform")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, allowPrivateNetwork = true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { _, _ ->
            Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
        })
        application { platformApi(service, runtime) }
        val boot = client.post("/api/v1/bootstrap") {
            contentType(ContentType.Application.Json)
            setBody("""{"email":"owner@example.com","password":"password","org_name":"acme"}""")
        }
        assertEquals(HttpStatusCode.OK, boot.status)
        val bootJson = platformJson.parseToJsonElement(boot.bodyAsText()).jsonObject
        val token = bootJson.str("token")!!
        val org = bootJson.str("org_id")!!
        val project = bootJson.str("project_id")!!
        val secret = client.post("/api/v1/orgs/$org/secrets") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"openai","value":"sk-test"}""")
        }
        assertEquals(HttpStatusCode.OK, secret.status)
        assertTrue(!secret.bodyAsText().contains("sk-test"))
        val config = client.post("/api/v1/orgs/$org/projects/$project/agent-configs") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"source":"{\"instruction\":\"help\",\"model\":{\"provider_config\":\"local\",\"name\":\"faux-1\"},\"tools\":{\"ask_question\":{},\"web_fetch\":{\"permission\":{\"mode\":\"always_deny\"}}}}","source_format":"json"}""")
        }
        val configId = platformJson.parseToJsonElement(config.bodyAsText()).jsonObject.str("id")!!
        val launched = client.post("/api/v1/orgs/$org/projects/$project/agents") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"config":"$configId","message":"hello"}""")
        }
        assertEquals(HttpStatusCode.OK, launched.status)
        val agentId = platformJson.parseToJsonElement(launched.bodyAsText()).jsonObject.str("id")!!
        runtime.drainOnce()
        val events = client.get("/api/v1/orgs/$org/projects/$project/agents/$agentId/events") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, events.status)
        val pool = client.post("/api/v1/orgs/$org/machine-pools") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"local-pool","provider":"local"}""")
        }
        assertEquals(HttpStatusCode.OK, pool.status)
        val machine = client.post("/api/v1/orgs/$org/machines") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"laptop"}""")
        }
        val machineToken = platformJson.parseToJsonElement(machine.bodyAsText()).jsonObject.str("token")!!
        val connected = client.post("/daemon/v1/connect") { header(HttpHeaders.Authorization, "Bearer $machineToken") }
        assertEquals(HttpStatusCode.OK, connected.status)
        val mcp = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
        }
        assertTrue(mcp.bodyAsText().contains("launch_agent"))
        val metrics = client.get("/metrics")
        assertTrue(metrics.bodyAsText().contains("autodev_agents"))
        val catalog = client.get("/api/v1/provider-catalog")
        assertTrue(catalog.bodyAsText().contains("gemini"))
        assertTrue(catalog.bodyAsText().contains("deepseek"))
        assertTrue(catalog.bodyAsText().contains("https://api.deepseek.com"))
        val memory = client.post("/api/v1/orgs/$org/projects/$project/memory-stores") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"notes"}""")
        }
        assertEquals(HttpStatusCode.OK, memory.status)
        val webhook = client.post("/api/v1/orgs/$org/projects/$project/webhooks") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"url":"http://127.0.0.1:9/hook","secret":"s","event_types":["agent_input"]}""")
        }
        assertEquals(HttpStatusCode.OK, webhook.status)
        val denied = compileAgentConfig(parseConfigSource("""{"instruction":"x","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{"permission":{"mode":"always_deny"}}}}""", "json"))
        assertEquals("always_deny", denied.tools.getValue("web_fetch").permission)
        val skill = client.post("/api/v1/orgs/$org/skills") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"review","description":"Review changes","body":"Read the diff first."}""")
        }
        assertEquals(HttpStatusCode.OK, skill.status)
        val cron = client.post("/api/v1/orgs/$org/projects/$project/cron-triggers") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"cron":"0 9 * * 1-5","timezone":"UTC","agent_id":"$agentId","message":"daily"}""")
        }
        assertEquals(HttpStatusCode.OK, cron.status)
        delay(10)
        runtime.close()
        store.close()
    }

    @Test fun ssrfBlocksLoopbackFetch() {
        try {
            UrlPolicy.checkPublicHttp("http://127.0.0.1/secret")
            error("expected failure")
        } catch (failure: IllegalArgumentException) {
            assertTrue(failure.message!!.contains("Private") || failure.message!!.contains("blocked") || failure.message!!.contains("Private network"))
        }
    }

    @Test fun yamlConfigCompilesPermissions() {
        val compiled = compileAgentConfig(parseConfigSource(
            """
            instruction: review
            model:
              provider_config: local
              name: faux-1
            tools:
              run_command:
                permission:
                  mode: always_ask
            """.trimIndent(),
            "yaml",
        ))
        assertEquals("always_ask", compiled.tools.getValue("run_command").permission)
        val listed = compileAgentConfig(parseConfigSource(
            """
            instruction: review
            model:
              provider_config: local
              name: faux-1
            machine_sources:
              - machine_name: laptop
            skills:
              - review
            memory_stores:
              - name: notes
                access: read_write
            """.trimIndent(),
            "yaml",
        ))
        assertEquals("laptop", listed.machines.single().str("machine_name"))
        assertEquals(listOf("review"), listed.skills)
        assertEquals("notes", listed.memoryStores.single().str("name"))
    }
}
