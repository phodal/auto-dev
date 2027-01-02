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
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlatformSecurityTest {
    @Test fun tenantIsolationCredentialsAndAssistantEvents() = testApplication {
        val dir = Files.createTempDirectory("autodev-platform-security")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { _, _ ->
            Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("visible-answer")))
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
        suspend fun authed(path: String, body: String? = null) = if (body == null) {
            client.get(path) { header(HttpHeaders.Authorization, "Bearer $token") }
        } else client.post(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }

        val secret = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/secrets", """{"name":"openai","value":"sk-live-secret"}""").bodyAsText()).jsonObject
        val provider = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/model-providers", """{"name":"local","api":"openai-completions","base_url":"http://127.0.0.1:9/v1","secret_id":"${secret.str("id")}"}""").bodyAsText()
        ).jsonObject
        authed("/api/v1/orgs/$org/projects/$project/grants", """{"kind":"provider","resource_id":"${provider.str("id")}"}""")
        val config = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agent-configs", """{"source":${platformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive("""{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}"""))},"source_format":"json"}""").bodyAsText()
        ).jsonObject
        val agent = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${config.str("id")}","message":"hello"}""").bodyAsText()
        ).jsonObject
        runtime.drainOnce()
        val events = authed("/api/v1/orgs/$org/projects/$project/agents/${agent.str("id")}/events").bodyAsText()
        assertTrue(events.contains("visible-answer"))
        assertTrue(!events.contains("sk-live-secret"))

        val caps = runtime.resolve(
            SessionSpec(agent.str("id")!!, boot.str("user_id")!!, "machine", agent.str("workspace")!!, "1", "local", config.str("id")!!)
        )
        assertEquals("sk-live-secret", caps.options.str("apiKey"))
        caps.close()

        store.put("agent", "agtforeign00000000001", jsonOf("id" to "agtforeign00000000001", "project_id" to "projforeign", "principal" to "usrforeign"), "orgforeign", "projforeign")
        store.appendEvent("projforeign", "agtforeign00000000001", jsonOf("event_kind" to "secret_event", "text" to "should-not-leak"))
        val leaked = authed("/api/v1/orgs/$org/projects/$project/agents/agtforeign00000000001/events")
        assertEquals(HttpStatusCode.NotFound, leaked.status)

        val otherProject = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/projects", """{"name":"other"}""").bodyAsText()).jsonObject
        store.put("tool_call", "tclforeign0000000001", jsonOf("id" to "tclforeign0000000001", "agent_id" to agent.str("id"), "state" to "ready"), org, otherProject.str("id"))
        val stolen = authed("/api/v1/orgs/$org/projects/$project/tool-calls/tclforeign0000000001/result", """{"result":"injected"}""")
        assertEquals(HttpStatusCode.NotFound, stolen.status)
        assertEquals("ready", store.get("tool_call", "tclforeign0000000001")!!.data.str("state"))

        runtime.close()
        store.close()
    }
}
