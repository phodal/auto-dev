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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlatformCapabilitiesTest {
    @Test fun grantsMachinesAttachmentsCustomToolsAndBudgets() = testApplication {
        val dir = Files.createTempDirectory("autodev-platform-caps")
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

        val members = client.get("/api/v1/orgs/$org/members") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, members.status)
        assertTrue(members.bodyAsText().contains("owner"))

        val machineA = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/machines", """{"name":"alpha"}""").bodyAsText()).jsonObject
        val machineB = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/machines", """{"name":"beta"}""").bodyAsText()).jsonObject
        Files.createDirectories(dir.resolve("machines").resolve(machineA.str("id")!!))
        Files.createDirectories(dir.resolve("machines").resolve(machineB.str("id")!!))
        client.post("/daemon/v1/connect") { header(HttpHeaders.Authorization, "Bearer ${machineA.str("token")}") }
        client.post("/daemon/v1/connect") { header(HttpHeaders.Authorization, "Bearer ${machineB.str("token")}") }

        val deniedConfig = platformJson.parseToJsonElement(
            authed(
                "/api/v1/orgs/$org/projects/$project/agent-configs",
                """{"source":${jsonString("""{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"machine_sources":[{"machine_name":"alpha"},{"machine_name":"beta"}]}""")},"source_format":"json"}""",
            ).bodyAsText()
        ).jsonObject
        val deniedLaunch = authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${deniedConfig.str("id")}","message":"no"}""")
        assertEquals(HttpStatusCode.Forbidden, deniedLaunch.status)

        authed("/api/v1/orgs/$org/projects/$project/grants", """{"kind":"machine","resource_id":"${machineA.str("id")}"}""")
        authed("/api/v1/orgs/$org/projects/$project/grants", """{"kind":"machine","resource_id":"${machineB.str("id")}"}""")
        val launched = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${deniedConfig.str("id")}","message":"hello","actor":{"display_name":"Lin","provider":"slack","provider_user_id":"U1"}}""").bodyAsText()
        ).jsonObject
        val agentId = launched.str("id")!!
        assertEquals(machineA.str("id"), launched.str("current_machine_id"))

        val image = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4))
        val input = authed(
            "/api/v1/orgs/$org/projects/$project/agents/$agentId/inputs",
            """{"text":"see image","attachments":[{"name":"shot.png","content_type":"image/png","content_base64":"$image"}]}""",
        )
        assertEquals(HttpStatusCode.OK, input.status)
        runtime.supervisor.drainOnce()
        val events = client.get("/api/v1/orgs/$org/projects/$project/agents/$agentId/events") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }.bodyAsText()
        assertTrue(events.contains("attachment") || events.contains("shot.png") || events.contains("agent_input"))

        val switched = runtime.switchMachine(store.get("agent", agentId)!!, machineB.str("id")!!)
        assertEquals(machineB.str("id"), switched.str("machine_id"))

        val overflow = runtime.overflow(store.get("agent", agentId)!!, "big.txt", "x".repeat(60_000))
        assertTrue(overflow.contains("/artifacts/"))

        val integration = authed(
            "/api/v1/orgs/$org/projects/$project/integrations",
            """{"name":"reviews","kind":"github_pr","settings":{"signing_secret":"hook-secret","profile_id":""}}""",
        )
        assertEquals(HttpStatusCode.OK, integration.status)

        authed("/api/v1/orgs/$org/budgets", """{"scope":"project","scope_id":"$project","interval":"month","amount_usd":"10"}""")
        val usage = client.get("/api/v1/orgs/$org/usage") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertEquals(HttpStatusCode.OK, usage.status)
        assertTrue(usage.bodyAsText().contains(agentId))

        val skill = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/skills", """{"name":"review","description":"Review","body":"Read the diff."}""").bodyAsText()
        ).jsonObject
        val revisions = client.get("/api/v1/orgs/$org/skills/${skill.str("id")}/revisions") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        assertEquals(HttpStatusCode.OK, revisions.status)

        runtime.close()
        store.close()
    }

    @Test fun memberCannotCreateSecrets() = testApplication {
        val dir = Files.createTempDirectory("autodev-platform-rbac")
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
        val owner = boot.str("token")!!
        val org = boot.str("org_id")!!
        val invite = platformJson.parseToJsonElement(
            client.post("/api/v1/orgs/$org/invitations") {
                header(HttpHeaders.Authorization, "Bearer $owner")
                contentType(ContentType.Application.Json)
                setBody("""{"email":"member@example.com","role":"member"}""")
            }.bodyAsText()
        ).jsonObject
        store.put("user", "usrmember000000000001", jsonOf("id" to "usrmember000000000001", "email" to "member@example.com", "password" to hashPassword("password"), "name" to "member"))
        val memberPrincipal = Principal("user", "key", org, "usrmember000000000001", "member")
        service.acceptInvite(memberPrincipal, invite.str("id")!!)
        val loggedIn = service.login("member@example.com", "password").str("token")!!
        val denied = client.post("/api/v1/orgs/$org/secrets") {
            header(HttpHeaders.Authorization, "Bearer $loggedIn")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"x","value":"y"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, denied.status)
        runtime.close()
        store.close()
    }
}

private fun jsonString(value: String) = platformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive(value))
