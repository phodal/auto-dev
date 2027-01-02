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
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
        val inputProps = document.obj("components")!!.obj("schemas")!!.obj("AgentInputRequest")!!.obj("properties")!!
        assertTrue(inputProps.obj("actor") != null)
        assertTrue(inputProps.obj("required_capabilities") != null)
        val catalogSchema = document.obj("paths")!!.obj("/api/v1/provider-catalog")!!.obj("get")!!
            .obj("responses")!!.obj("200")!!.obj("content")!!.obj("application/json")!!.obj("schema")!!
        assertEquals("array", catalogSchema.str("type"))
        val sse = document.obj("paths")!!.obj("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/events/stream")!!.obj("get")!!
            .obj("responses")!!.obj("200")!!.obj("content")!!
        assertTrue(sse.containsKey("text/event-stream"))
        assertEquals("user_id", document.obj("components")!!.obj("schemas")!!.obj("Principal")!!.obj("properties")!!.keys.first { it == "user_id" })
        assertTrue("invocation_id" in document.obj("components")!!.obj("schemas")!!.obj("Invocation")!!.obj("properties")!!.keys)
        val schemasObj = document.obj("components")!!.obj("schemas")!!
        assertTrue("passed" in schemasObj.obj("VerifyRequest")!!.obj("properties")!!.keys)
        assertFalse("outcome" in schemasObj.obj("VerifyRequest")!!.obj("properties")!!.keys)
        assertTrue("token" in schemasObj.obj("AcceptInviteResponse")!!.obj("properties")!!.keys)
        assertEquals(
            "InputAck",
            document.obj("paths")!!.obj("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/inputs")!!
                .obj("post")!!.obj("responses")!!.obj("200")!!.obj("content")!!
                .obj("application/json")!!.obj("schema")!!.str("\$ref")!!.substringAfterLast("/"),
        )
        assertEquals(
            "AcceptInviteResponse",
            document.obj("paths")!!.obj("/api/v1/invitations/{id}/accept")!!
                .obj("post")!!.obj("responses")!!.obj("200")!!.obj("content")!!
                .obj("application/json")!!.obj("schema")!!.str("\$ref")!!.substringAfterLast("/"),
        )
        assertTrue(schemasObj.obj("Principal")!!.obj("properties")!!.obj("user_id")!!.bool("nullable") == true)
        val destroy = document.obj("paths")!!.obj("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/workspace/destroy")!!.obj("post")!!
        assertEquals(false, destroy.obj("requestBody")!!.bool("required"))
        assertTrue(document.obj("paths")!!.obj("/daemon/v1/connect")!!.obj("post")!!.obj("requestBody") == null)
        val download = document.obj("paths")!!.obj("/api/v1/orgs/{org}/projects/{project}/agents/{agent}/artifacts/{artifact}")!!.obj("get")!!
            .obj("responses")!!.obj("200")!!.obj("content")!!.obj("*/*")!!.obj("schema")!!
        assertEquals("binary", download.str("format"))

        val catalog = platformJson.parseToJsonElement(client.get("/api/v1/provider-catalog").bodyAsText())
        assertTrue(catalog is JsonArray)
        val boot = platformJson.parseToJsonElement(
            client.post("/api/v1/bootstrap") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"owner@example.com","password":"password","org_name":"acme"}""")
            }.bodyAsText(),
        ).jsonObject
        val me = platformJson.parseToJsonElement(
            client.get("/api/v1/me") { header(HttpHeaders.Authorization, "Bearer ${boot.str("token")}") }.bodyAsText(),
        ).jsonObject
        assertTrue(me.str("user_id") != null)
        assertTrue(me["projects"] is JsonArray)
        runtime.close()
        sessions.close()
        store.close()
    }
}
