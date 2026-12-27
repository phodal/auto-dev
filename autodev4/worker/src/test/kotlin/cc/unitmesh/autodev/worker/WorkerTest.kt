package cc.unitmesh.autodev.worker

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.ToolCall
import cc.unitmesh.autodev.ai.ToolDeclaration
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionHost
import cc.unitmesh.autodev.host.Permission
import cc.unitmesh.autodev.host.Registration
import cc.unitmesh.autodev.host.jvm.toolsFrom
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WorkerTest {
    @Test fun remoteReadGoesThroughHostAuthorization() = testApplication {
        val root = Files.createTempDirectory("worker")
        Files.writeString(root.resolve("note.txt"), "from-worker")
        application { worker(root) }
        val env = RemoteExecutionEnv("remote-sandbox", "", client.config {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
        })
        val text = env.files.read("note.txt", OperationContext("call-1", AbortSignal()))
        assertEquals("from-worker", text)

        var authorized = 0
        val model = Model("fixture", "local", "test")
        val host = ExecutionHost(
            ExecutionBinding("owner", "session", "remote-sandbox", root.toString()),
            SessionManager.inMemory(root.toString(), "session"),
            model,
            ModelStream { request, _ ->
                if (request.messages.last().role == "toolResult") {
                    Message.assistant(model, listOf(textBlock("from-worker")))
                } else {
                    Message.assistant(
                        model,
                        listOf(ToolCall("call-1", "read", buildJsonObject { put("path", "note.txt") }).fields),
                        StopReason.TOOL_USE,
                    )
                }
            },
            toolsFrom(env, setOf(Effect.READ)),
            Authorizer { authorized++; Permission.Allow },
        )
        val run = host.prompt("read")
        host.close()
        assertTrue(authorized > 0)
        assertEquals("from-worker", run.messages.last().text)

        var deniedReads = 0
        val denied = ExecutionHost(
            ExecutionBinding("owner", "denied", "remote-sandbox", root.toString()),
            SessionManager.inMemory(root.toString(), "denied"),
            model,
            ModelStream { request, _ ->
                if (request.messages.last().role == "toolResult") {
                    deniedReads++
                    Message.assistant(model, listOf(textBlock(request.messages.last().text)))
                } else {
                    Message.assistant(
                        model,
                        listOf(ToolCall("call-2", "read", buildJsonObject { put("path", "note.txt") }).fields),
                        StopReason.TOOL_USE,
                    )
                }
            },
            toolsFrom(env, setOf(Effect.READ)),
            Authorizer { Permission.Deny("no reads") },
        )
        val deniedRun = denied.prompt("read")
        denied.close()
        assertEquals(1, deniedReads)
        assertTrue(deniedRun.messages.any { it.text.contains("no reads") || it.role == "toolResult" })
    }

    @Test fun offlineWorkerFailsExplicitly() = runTest {
        val failed = runCatching {
            RemoteExecutionEnvFactory(emptyMap()).create(
                ExecutionBinding("owner", "session", "remote-sandbox", "/workspace")
            )
        }
        assertTrue(failed.isFailure)
        assertTrue(failed.exceptionOrNull()?.message.orEmpty().contains("offline"))
    }

    @Test fun workerRejectsPathEscape() = testApplication {
        val root = Files.createTempDirectory("worker-escape")
        application { worker(root) }
        val response = client.post("/v1/files/read") {
            contentType(ContentType.Application.Json)
            setBody("""{"path":"../secret"}""")
        }
        assertTrue(response.status != HttpStatusCode.OK, response.bodyAsText())
    }
}
