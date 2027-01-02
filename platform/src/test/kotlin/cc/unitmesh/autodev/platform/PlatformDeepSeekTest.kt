package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.Message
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlatformDeepSeekTest {
    @Test fun catalogCompileGrantAndSecretInjection() = testApplication {
        val dir = Files.createTempDirectory("autodev-platform-deepseek")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { request, _ ->
            Message.assistant(request.model, listOf(textBlock("deepseek-fixture-reply")))
        })
        application { platformApi(service, runtime) }

        val catalog = platformJson.parseToJsonElement(client.get("/api/v1/provider-catalog").bodyAsText()).jsonArray
        val deepseek = catalog.map { it.jsonObject }.single { it.str("name") == "deepseek" }
        assertEquals("openai-completions", deepseek.str("api"))
        assertEquals("https://api.deepseek.com", deepseek.str("base_url"))
        assertEquals("deepseek-flash", deepseek.str("default_model"))

        val compiled = compileAgentConfig(
            parseConfigSource(
                """{"instruction":"help","model":{"provider_config":"deepseek","name":"deepseek-flash"}}""",
                "json",
            ),
        )
        assertEquals("deepseek", compiled.provider)
        assertEquals("deepseek-flash", compiled.model)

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

        val fixtureKey = "fixture-deepseek-token"
        val secretResponse = authed("/api/v1/orgs/$org/secrets", """{"name":"deepseek","value":"$fixtureKey"}""")
        assertEquals(HttpStatusCode.OK, secretResponse.status)
        assertFalse(secretResponse.bodyAsText().contains(fixtureKey))
        val secret = platformJson.parseToJsonElement(secretResponse.bodyAsText()).jsonObject

        val created = authed(
            "/api/v1/orgs/$org/model-providers",
            """{"name":"deepseek","secret_id":"${secret.str("id")}"}""",
        )
        assertEquals(HttpStatusCode.OK, created.status)
        val provider = platformJson.parseToJsonElement(created.bodyAsText()).jsonObject
        assertEquals("openai-completions", provider.str("api"))
        assertEquals("https://api.deepseek.com", provider.str("base_url"))
        assertEquals(secret.str("id"), provider.str("secret_id"))
        assertFalse(created.bodyAsText().contains(fixtureKey))

        val config = platformJson.parseToJsonElement(
            authed(
                "/api/v1/orgs/$org/projects/$project/agent-configs",
                """{"source":${platformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive("""{"instruction":"help","model":{"provider_config":"deepseek","name":"deepseek-flash"}}"""))},"source_format":"json"}""",
            ).bodyAsText(),
        ).jsonObject
        val denied = authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${config.str("id")}","message":"hello"}""")
        assertEquals(HttpStatusCode.Forbidden, denied.status)

        authed("/api/v1/orgs/$org/projects/$project/grants", """{"kind":"provider","resource_id":"${provider.str("id")}"}""")
        val launched = authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${config.str("id")}","message":"hello"}""")
        assertEquals(HttpStatusCode.OK, launched.status)
        val agent = platformJson.parseToJsonElement(launched.bodyAsText()).jsonObject
        runtime.drainOnce()

        val events = authed("/api/v1/orgs/$org/projects/$project/agents/${agent.str("id")}/events").bodyAsText()
        assertTrue(events.contains("deepseek-fixture-reply"))
        assertFalse(events.contains(fixtureKey))

        val caps = runtime.resolve(
            SessionSpec(agent.str("id")!!, boot.str("user_id")!!, "machine", agent.str("workspace")!!, "1", "deepseek", config.str("id")!!),
        )
        assertEquals("deepseek", caps.model.provider)
        assertEquals("deepseek-flash", caps.model.id)
        assertEquals("openai-completions", caps.model.api)
        assertEquals("https://api.deepseek.com", caps.model.fields.str("baseUrl"))
        assertEquals(fixtureKey, caps.options.str("apiKey"))
        assertFalse(caps.model.fields.toString().contains(fixtureKey))
        caps.close()

        runtime.close()
        store.close()
    }

    @Test fun catalogDefaultsStayOffUnknownProviders() {
        val dir = Files.createTempDirectory("autodev-platform-deepseek-missing")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val boot = service.bootstrap("owner@example.com", "password", "acme")
        val principal = service.authenticate("Bearer ${boot.str("token")}")
        try {
            service.createProvider(principal, "custom-proxy", null, null, null)
            error("expected missing base_url")
        } catch (failure: PlatformException) {
            assertEquals(400, failure.status)
        }
        store.close()
    }
}
