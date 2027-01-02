package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.host.jvm.supervisor.SessionSpec
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PlatformToolSurfaceTest {
    @Test fun storageSkillMachineProcessToolsGeminiAndOfflineSwitch() = testApplication {
        val dir = Files.createTempDirectory("autodev-platform-tools-surface")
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

        authed("/api/v1/orgs/$org/skills", """{"name":"review","description":"Review","body":"skill-tool-body"}""")
        authed("/api/v1/orgs/$org/projects/$project/memory-stores", """{"name":"notes"}""")
        val config = platformJson.parseToJsonElement(
            authed(
                "/api/v1/orgs/$org/projects/$project/agent-configs",
                """{"source":${platformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive("""{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"skills":["review"],"memory_stores":[{"name":"notes","access":"read_write"}],"tools":{"storage_list":{},"storage_read":{},"storage_write":{},"run_command":{"permission":{"mode":"always_allow"}},"write_process":{"permission":{"mode":"always_allow"}},"read_process":{},"stop_process":{},"list_machines":{},"inspect_machine":{}}}"""))},"source_format":"json"}""",
            ).bodyAsText(),
        ).jsonObject
        val agent = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${config.str("id")}"}""").bodyAsText(),
        ).jsonObject
        val agentRecord = store.get("agent", agent.str("id")!!)!!
        val compiled = compileAgentConfig(parseConfigSource(store.get("config", config.str("id")!!)!!.data.str("source")!!, "json"))
        val tools = PlatformTools(service, runtime, HttpFetch(true)).registrations(agentRecord, compiled).associateBy { it.tool.name }

        val skill = tools.getValue("skill").tool.execute("s", jsonOf("name" to "review"), AbortSignal()) { }
        assertTrue(skill.toString().contains("skill-tool-body"))
        tools.getValue("storage_write").tool.execute("w", jsonOf("path" to "/memory/notes/todo.md", "content" to "from-tool"), AbortSignal()) { }
        val read = tools.getValue("storage_read").tool.execute("r", jsonOf("path" to "/memory/notes/todo.md"), AbortSignal()) { }
        assertTrue(read.toString().contains("from-tool"))
        val listed = tools.getValue("list_machines").tool.execute("l", jsonOf(), AbortSignal()) { }
        assertTrue(listed.toString().contains(agentRecord.data.str("current_machine_id")!!))
        tools.getValue("inspect_machine").tool.execute("i", jsonOf("machine_id" to agentRecord.data.str("current_machine_id")), AbortSignal()) { }

        val started = tools.getValue("run_command").tool.execute("c", jsonOf("command" to "cat", "wait_ms" to 0), AbortSignal()) { }
        val processId = Regex("prc[a-z0-9]+").find(started.toString())!!.value
        tools.getValue("write_process").tool.execute("wp", jsonOf("process_id" to processId, "data" to "tool-stdin\n"), AbortSignal()) { }
        waitUntil(3_000) { runtime.processState(processId).contains("tool-stdin") }
        val processRead = tools.getValue("read_process").tool.execute("rp", jsonOf("process_id" to processId), AbortSignal()) { }
        assertTrue(processRead.toString().contains("tool-stdin"))
        tools.getValue("stop_process").tool.execute("sp", jsonOf("process_id" to processId), AbortSignal()) { }

        val machineA = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/machines", """{"name":"alpha"}""").bodyAsText()).jsonObject
        val machineB = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/machines", """{"name":"beta"}""").bodyAsText()).jsonObject
        Files.createDirectories(dir.resolve("machines").resolve(machineA.str("id")!!))
        Files.createDirectories(dir.resolve("machines").resolve(machineB.str("id")!!))
        client.post("/daemon/v1/connect") { header(HttpHeaders.Authorization, "Bearer ${machineA.str("token")}") }
        client.post("/daemon/v1/connect") { header(HttpHeaders.Authorization, "Bearer ${machineB.str("token")}") }
        authed("/api/v1/orgs/$org/projects/$project/grants", """{"kind":"machine","resource_id":"${machineA.str("id")}"}""")
        authed("/api/v1/orgs/$org/projects/$project/grants", """{"kind":"machine","resource_id":"${machineB.str("id")}"}""")
        val machineConfig = platformJson.parseToJsonElement(
            authed(
                "/api/v1/orgs/$org/projects/$project/agent-configs",
                """{"source":${platformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive("""{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"machine_sources":[{"machine_name":"alpha"},{"machine_name":"beta"}]}"""))},"source_format":"json"}""",
            ).bodyAsText(),
        ).jsonObject
        val machineAgent = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${machineConfig.str("id")}"}""").bodyAsText(),
        ).jsonObject
        service.machines.markOffline(machineB.str("id")!!)
        val offline = assertFailsWith<PlatformException> {
            runtime.switchMachine(store.get("agent", machineAgent.str("id")!!)!!, machineB.str("id")!!)
        }
        assertEquals(409, offline.status)

        val gemini = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/model-providers", """{"name":"gemini"}""").bodyAsText(),
        ).jsonObject
        assertEquals("google-generative", gemini.str("api"))
        authed("/api/v1/orgs/$org/projects/$project/grants", """{"kind":"provider","resource_id":"${gemini.str("id")}"}""")
        val geminiConfig = platformJson.parseToJsonElement(
            authed(
                "/api/v1/orgs/$org/projects/$project/agent-configs",
                """{"source":${platformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive("""{"instruction":"help","model":{"provider_config":"gemini","name":"gemini-flash"}}"""))},"source_format":"json"}""",
            ).bodyAsText(),
        ).jsonObject
        val geminiAgent = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${geminiConfig.str("id")}"}""").bodyAsText(),
        ).jsonObject
        val caps = runtime.resolve(
            SessionSpec(geminiAgent.str("id")!!, boot.str("user_id")!!, "machine", geminiAgent.str("workspace")!!, "1", "gemini", geminiConfig.str("id")!!),
        )
        assertEquals("google-generative", caps.model.api)
        assertEquals("https://generativelanguage.googleapis.com/v1beta", caps.model.fields.str("baseUrl"))
        caps.close()

        runtime.close()
        store.close()
    }
}
