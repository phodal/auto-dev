package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlatformOpenApiTest {
    @Test fun openApiCoversMajorRouteGroupsAndSchemas() = testApplication {
        val dir = Files.createTempDirectory("autodev-openapi")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { _, _ ->
            Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
        })
        application { platformApi(service, runtime) }

        val document = platformJson.parseToJsonElement(client.get("/api/openapi.json").bodyAsText()).jsonObject
        val paths = document.obj("paths")!!.keys
        assertTrue(paths.size >= 60, "expected the public route table, got ${paths.size}")
        assertTrue("/api/v1/bootstrap" in paths)
        assertTrue("/api/v1/login" in paths)
        assertTrue("/api/v1/me" in paths)
        assertTrue("/api/v1/orgs/{org}/projects/{project}/agents" in paths)
        assertTrue("/api/v1/orgs/{org}/machines" in paths)
        assertTrue("/api/v1/orgs/{org}/projects/{project}/tool-calls" in paths)
        assertTrue("/api/v1/orgs/{org}/projects/{project}/integrations" in paths)
        assertTrue("/api/v1/orgs/{org}/secrets" in paths)
        val schemas = document.obj("components")!!.obj("schemas")!!.keys
        assertTrue("LaunchAgentRequest" in schemas)
        assertTrue("SecretCreateRequest" in schemas)
        assertTrue("IntegrationRequest" in schemas)
        assertTrue("Machine" in schemas)
        val launch = document.obj("paths")!!.obj("/api/v1/orgs/{org}/projects/{project}/agents")!!.obj("post")!!
        assertTrue(launch.obj("requestBody") != null)
        assertTrue(launch.toString().contains("LaunchAgentRequest"))
        assertEquals("启动 Agent", launch.str("summary"))
        val tags = document["tags"]!!.jsonArray
        assertTrue(tags.isNotEmpty())
        assertEquals("auth", tags.first().jsonObject.str("name"))
        val attachments = document.obj("components")!!.obj("schemas")!!
            .obj("AgentInputRequest")!!.obj("properties")!!.obj("attachments")!!
        assertEquals("array", attachments.str("type"))
        assertEquals("#/components/schemas/ArtifactUploadRequest", attachments.obj("items")!!["\$ref"]!!.jsonPrimitive.content)
        runtime.close()
        sessions.close()
        store.close()
    }
}
