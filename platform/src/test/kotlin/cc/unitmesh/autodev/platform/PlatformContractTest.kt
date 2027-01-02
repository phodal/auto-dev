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
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlatformContractTest {
    @Test fun remainingControlPlaneMachineQueueAndToolContracts() = testApplication {
        val dir = Files.createTempDirectory("autodev-platform-contract")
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
        suspend fun authed(path: String, body: String? = null) = if (body == null) {
            client.get(path) { header(HttpHeaders.Authorization, "Bearer $token") }
        } else client.post(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }

        assertEquals(HttpStatusCode.OK, client.get("/console").status)
        val openApi = client.get("/api/openapi.json").bodyAsText()
        assertTrue(openApi.contains("/api/v1/login"))
        assertTrue(openApi.contains("/api/v1/orgs/{org}/projects/{project}/agents"))
        assertTrue(openApi.contains("/api/v1/orgs/{org}/machines"))
        assertTrue(openApi.contains("/api/v1/orgs/{org}/secrets"))
        assertTrue(openApi.contains("/api/v1/orgs/{org}/projects/{project}/integrations"))
        assertTrue(openApi.contains("LaunchAgentRequest"))
        assertTrue(client.get("/healthz").bodyAsText().contains("ok"))

        val orgKey = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/api-keys", """{"name":"svc"}""").bodyAsText()).jsonObject
        assertTrue(orgKey.str("token")!!.startsWith("adk_org_"))

        val secret = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/secrets", """{"name":"k","value":"one"}""").bodyAsText()).jsonObject
        val rotated = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/secrets/${secret.str("id")}/rotate", """{"value":"two"}""").bodyAsText()).jsonObject
        assertEquals(2, rotated.int("version"))
        assertEquals("two", service.secretValue(org, secret.str("id")!!))

        val provider = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/model-providers", """{"name":"local","api":"openai-completions","base_url":"http://127.0.0.1:9/v1"}""").bodyAsText()
        ).jsonObject
        authed("/api/v1/orgs/$org/projects/$project/grants", """{"kind":"provider","resource_id":"${provider.str("id")}"}""")
        authed("/api/v1/orgs/$org/otel-exporters", """{"endpoint":"http://127.0.0.1:9/otel"}""")

        val config1 = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agent-configs", """{"source":${quote("""{"instruction":"one","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{"deferred":true}}}""")},"source_format":"json"}""").bodyAsText()
        ).jsonObject
        val compiled = compileAgentConfig(parseConfigSource("""{"instruction":"one","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{"deferred":true}}}""", "json"))
        assertTrue(compiled.tools.getValue("web_fetch").deferred)
        assertTrue(compiled.tools.containsKey("tool_search"))
        val config2 = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agent-configs", """{"source":${quote("""{"instruction":"two","model":{"provider_config":"local","name":"faux-1"}}""")},"source_format":"json"}""").bodyAsText()
        ).jsonObject
        val profile = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agent-profiles", """{"name":"default","config_id":"${config1.str("id")}"}""").bodyAsText()
        ).jsonObject
        authed("/api/v1/orgs/$org/projects/$project/agent-profiles/${profile.str("id")}/config", """{"config_id":"${config2.str("id")}"}""")

        val offline = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/machines", """{"name":"offline-box"}""").bodyAsText()).jsonObject
        authed("/api/v1/orgs/$org/projects/$project/grants", """{"kind":"machine","resource_id":"${offline.str("id")}"}""")
        val offlineConfig = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agent-configs", """{"source":${quote("""{"instruction":"x","model":{"provider_config":"local","name":"faux-1"},"machine_sources":[{"machine_name":"offline-box"}]}""")},"source_format":"json"}""").bodyAsText()
        ).jsonObject
        val offlineLaunch = authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${offlineConfig.str("id")}"}""")
        assertEquals(HttpStatusCode.Conflict, offlineLaunch.status)

        val agent = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agents", """{"profile":"${profile.str("id")}","message":"hello"}""").bodyAsText()
        ).jsonObject
        val agentId = agent.str("id")!!
        runtime.drainOnce()
        authed("/api/v1/orgs/$org/projects/$project/agents/$agentId/config", """{"config_id":"${config1.str("id")}"}""")
        assertEquals(config1.str("id"), store.get("agent", agentId)!!.data.str("config_id"))

        val queued = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agents/$agentId/inputs", """{"request_id":"q1","text":"later","delivery_mode":"queued"}""").bodyAsText()
        ).jsonObject
        authed("/api/v1/orgs/$org/projects/$project/agents/$agentId/inputs/q1/cancel", "{}")
        assertEquals("canceled", store.get("input", "q1")!!.data.str("state"))
        assertTrue(queued.str("request_id") == "q1")
        authed("/api/v1/orgs/$org/projects/$project/agents/$agentId/inputs", """{"request_id":"q2","text":"steer me","delivery_mode":"queued"}""")
        authed("/api/v1/orgs/$org/projects/$project/agents/$agentId/inputs/q2/promote_to_steering", "{}")
        assertEquals("delivered", store.get("input", "q2")!!.data.str("state"))

        val events = authed("/api/v1/orgs/$org/projects/$project/agents/$agentId/events")
        assertEquals(HttpStatusCode.OK, events.status)
        val trace = authed("/api/v1/orgs/$org/projects/$project/agents/$agentId/turns/t1/trace")
        assertEquals(HttpStatusCode.OK, trace.status)

        val memory = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/projects/$project/memory-stores", """{"name":"notes"}""").bodyAsText()).jsonObject
        val agentRecord = store.get("agent", agentId)!!
        val compiledMem = compileAgentConfig(parseConfigSource("""{"instruction":"x","model":{"provider_config":"local","name":"faux-1"},"memory_stores":[{"name":"notes","access":"read_write"}]}""", "json"))
        runtime.storageWrite(agentRecord, compiledMem, "/memory/notes/todo.md", "hello memory")
        assertEquals("hello memory", runtime.storageRead(agentRecord, "/memory/notes/todo.md"))
        assertTrue(memory.str("name") == "notes")

        val peer = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${config2.str("id")}"}""").bodyAsText()
        ).jsonObject
        runtime.grantAgentAccess(agentRecord.id, peer.str("id")!!)
        runtime.messageAgent(agentRecord, peer.str("id")!!, "please review")
        val peerView = runtime.readAgent(agentRecord, peer.str("id")!!)
        assertTrue(peerView.contains("agent_id"))
        assertTrue(peerView.contains("status"))
        assertTrue(peerView.contains("cost"))
        assertTrue(!peerView.contains("event_kind"))

        val pool = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/machine-pools", """{"name":"local-pool","provider":"local"}""").bodyAsText()).jsonObject
        val created = runtime.createPoolMachine(agentRecord, pool.str("id"))
        assertTrue(runtime.listMachines(store.get("agent", agentId)!!).any { it.str("machine_id") == created.str("id") })
        runtime.inspectMachine(store.get("agent", agentId)!!, created.str("id"))
        runtime.deletePoolMachine(store.get("agent", agentId)!!, created.str("id")!!)

        val cron = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/cron-triggers", """{"cron":"0 9 * * 1-5","timezone":"UTC","agent_id":"$agentId","message":"cron-fire"}""").bodyAsText()
        ).jsonObject
        store.put("cron", cron.str("id")!!, kotlinx.serialization.json.JsonObject(store.get("cron", cron.str("id")!!)!!.data + ("next_run_at" to kotlinx.serialization.json.JsonPrimitive(1))), org, project)
        Maintenance(service, runtime, HttpFetch(true)).runOnce(System.currentTimeMillis())
        assertTrue(store.list("input", projectId = project).any { it.data.str("text") == "cron-fire" })

        val discordKeys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val discordPublic = discordKeys.public.encoded.takeLast(32).joinToString("") { "%02x".format(it) }
        val discord = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/integrations", """{"name":"discordbot","kind":"discord_thread","settings":{"signing_secret":"$discordPublic"}}""").bodyAsText()
        ).jsonObject
        val discordBody = """{"config":"${config2.str("id")}","content":"from discord","author":{"id":"D1","username":"dee"}}"""
        val discordTimestamp = "1710000000"
        val discordSigner = java.security.Signature.getInstance("Ed25519")
        discordSigner.initSign(discordKeys.private)
        discordSigner.update((discordTimestamp + discordBody).toByteArray())
        val discordSignature = discordSigner.sign().joinToString("") { "%02x".format(it) }
        val discordLaunch = client.post("/api/v1/orgs/$org/projects/$project/integrations/${discord.str("id")}/events") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header("X-Signature-Ed25519", discordSignature)
            header("X-Signature-Timestamp", discordTimestamp)
            contentType(ContentType.Application.Json)
            setBody(discordBody)
        }
        assertEquals(HttpStatusCode.OK, discordLaunch.status)
        val agentsAfterUser = store.list("agent", projectId = project).size
        val botBody = """{"config":"${config2.str("id")}","content":"bot echo","author":{"id":"BOT","username":"discordbot","bot":true}}"""
        val botTimestamp = "1710000001"
        val botSigner = java.security.Signature.getInstance("Ed25519")
        botSigner.initSign(discordKeys.private)
        botSigner.update((botTimestamp + botBody).toByteArray())
        val botSignature = botSigner.sign().joinToString("") { "%02x".format(it) }
        val botLaunch = client.post("/api/v1/orgs/$org/projects/$project/integrations/${discord.str("id")}/events") {
            header("X-Signature-Ed25519", botSignature)
            header("X-Signature-Timestamp", botTimestamp)
            contentType(ContentType.Application.Json)
            setBody(botBody)
        }
        assertEquals(HttpStatusCode.OK, botLaunch.status)
        assertTrue(botLaunch.bodyAsText().contains("self_authored"))
        assertEquals(agentsAfterUser, store.list("agent", projectId = project).size)

        val parsed = Integrations.parse("discord_thread", platformJson.parseToJsonElement("""{"content":"hi","author":{"id":"1","username":"a"}}""").jsonObject)
        assertEquals("hi", parsed.text)
        assertEquals("discord", parsed.actor?.str("provider"))
        assertEquals("1", parsed.actor?.str("provider_user_id"))

        runtime.close()
        store.close()
    }
}

private fun quote(value: String) = platformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive(value))
