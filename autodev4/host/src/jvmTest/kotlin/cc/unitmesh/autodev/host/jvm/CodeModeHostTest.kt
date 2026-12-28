package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.agent.AgentEvent
import cc.unitmesh.autodev.agent.BeforeTool
import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.objects
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.coding.tools.DEFAULT_MAX_BYTES
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.Permission
import cc.unitmesh.autodev.host.plugins.HostPlugin
import cc.unitmesh.autodev.host.plugins.PluginGrant
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

class CodeModeHostTest {
    private fun workspace(test: suspend (root: Path, home: Path) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("autodev3-codemode-").toRealPath()
        try {
            withTimeout(45_000) { test(Files.createDirectory(dir.resolve("repo")), dir.resolve("sessions")) }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun sse(index: Int, tool: String?, arguments: String): String {
        val json = buildJsonObject {
            putJsonArray("choices") {
                addJsonObject {
                    put("index", 0)
                    put("finish_reason", if (tool != null) "tool_calls" else "stop")
                    putJsonObject("delta") {
                        if (tool == null) put("content", "Finished")
                        else putJsonArray("tool_calls") {
                            addJsonObject {
                                put("index", 0)
                                put("id", "call-$index")
                                put("type", "function")
                                putJsonObject("function") {
                                    put("name", tool)
                                    put("arguments", arguments)
                                }
                            }
                        }
                    }
                }
            }
        }
        return "data: $json\n\ndata: [DONE]\n\n"
    }

    private fun serve(script: String, requests: CopyOnWriteArrayList<JsonObject>): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { connection ->
            connection.use { exchange ->
                requests += Json.parseToJsonElement(exchange.requestBody.readAllBytes().decodeToString()).jsonObject
                val payload = if (requests.size == 1) {
                    sse(0, "codemode", buildJsonObject { put("code", script) }.toString())
                } else sse(1, null, "")
                val data = payload.encodeToByteArray()
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, data.size.toLong())
                exchange.responseBody.write(data)
            }
        }
        server.start()
        return server
    }

    private fun model(server: HttpServer) = Model(buildJsonObject {
        put("baseUrl", "http://127.0.0.1:${server.address.port}/v1")
        put("id", "loopback")
        put("provider", "local")
        put("api", "openai-completions")
    })

    @Test fun javascriptReadsRealWorkspaceToolsAndRecordsNestedCalls() = workspace { root, home ->
        Files.writeString(root.resolve("notes.txt"), "alpha\nbeta needle\n")
        Files.writeString(root.resolve("readme.md"), "workspace file\n")
        val requests = CopyOnWriteArrayList<JsonObject>()
        val server = serve(
            """
            const listing = await tools.ls({});
            const found = await tools.find({ pattern: "*.txt" });
            const matches = await tools.grep({ pattern: "needle" });
            const body = await tools.read({ path: "notes.txt" });
            const visible = await searchTools("read");
            text(visible);
            return [listing, found, matches, body].join("\n---\n");
            """.trimIndent(),
            requests
        )
        try {
            LocalCodingAgent.open(
                root, home, model(server), sessionId = "codemode-read",
                modelOptions = buildJsonObject { put("apiKey", "test") },
                loadProjectResources = false, codeMode = true
            ).use { agent ->
                val starts = mutableListOf<AgentEvent.MessageStart>()
                agent.runtime.subscribe { event, _ ->
                    if (event is AgentEvent.MessageStart && event.message.role == "toolResult") starts += event
                }
                val run = agent.prompt("inspect the workspace with code mode")
                val result = run.messages.single { it.role == "toolResult" }
                assertEquals(JsonPrimitive(false), result.fields["isError"] ?: JsonPrimitive(false), result.text)
                assertContains(result.text, "notes.txt")
                assertContains(result.text, "beta needle")
                assertContains(result.text, "readme.md")
                assertContains(result.text, "read")
                val nested = assertNotNull(result.fields["nestedCalls"] as? JsonObject)
                val names = nested.objects("calls").map { it.string("name") }
                assertEquals(listOf("ls", "find", "grep", "read"), names)
                assertTrue(nested.objects("calls").all { it.string("status") == "ok" })
                assertEquals(nested, starts.single().message.fields["nestedCalls"])
                assertTrue(requests.first().objects("tools").any {
                    it.getValue("function").jsonObject.string("name") == "codemode"
                })
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun sqliteCodeModePersistsNestedCallsAndReopensWithoutReplaying() = workspace { root, home ->
        Files.writeString(root.resolve("notes.txt"), "durable code mode")
        val requests = CopyOnWriteArrayList<JsonObject>()
        val server = serve("return await tools.read({ path: 'notes.txt' });", requests)
        try {
            LocalCodingAgent.open(
                root, home, model(server), sessionId = "codemode-sqlite",
                modelOptions = buildJsonObject { put("apiKey", "test") },
                loadProjectResources = false, codeMode = true, storage = SessionStorage.SQLITE
            ).use { agent ->
                val result = agent.prompt("read using code mode").messages.single { it.role == "toolResult" }
                assertContains(result.text, "durable code mode")
                val calls = assertNotNull(result.fields["nestedCalls"] as? JsonObject).objects("calls")
                assertEquals("read", calls.single().string("name"))
                assertEquals("ok", calls.single().string("status"))
            }
            val completedRequests = requests.size
            Files.delete(root.resolve("notes.txt"))
            LocalCodingAgent.open(
                root, home, model(server), sessionId = "codemode-sqlite",
                modelOptions = buildJsonObject { put("apiKey", "test") },
                loadProjectResources = false, codeMode = true, storage = SessionStorage.SQLITE,
                createIfMissing = false
            ).use { agent ->
                val result = agent.conversation().single { it.role == "toolResult" }
                assertContains(result.text, "durable code mode")
                assertNotNull(result.fields["nestedCalls"])
                assertEquals(completedRequests, requests.size)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun unauthorizedAndNonReadToolsAreRejected() = workspace { root, home ->
        Files.writeString(root.resolve("secret.txt"), "keep")
        val requests = CopyOnWriteArrayList<JsonObject>()
        val denied = serve(
            """
            try { await tools.read({ path: "secret.txt" }); return "leaked"; }
            catch (error) { return String(error); }
            """.trimIndent(),
            requests
        )
        try {
            LocalCodingAgent.open(
                root, home, model(denied), sessionId = "codemode-deny",
                authorizer = Authorizer { operation ->
                    if (operation.toolName == "codemode") Permission.Allow else Permission.Deny("denied by host")
                },
                modelOptions = buildJsonObject { put("apiKey", "test") },
                loadProjectResources = false, codeMode = true
            ).use { agent ->
                val result = agent.prompt("try read").messages.single { it.role == "toolResult" }
                assertContains(result.text, "denied by host")
                val nested = assertNotNull(result.fields["nestedCalls"] as? JsonObject)
                assertEquals("error", nested.objects("calls").single().string("status"))
            }
        } finally {
            denied.stop(0)
        }

        val writes = CopyOnWriteArrayList<JsonObject>()
        val writeServer = serve(
            """
            try { await tools.write({ path: "secret.txt", content: "changed" }); return "wrote"; }
            catch (error) { return String(error); }
            """.trimIndent(),
            writes
        )
        try {
            LocalCodingAgent.open(
                root, home, model(writeServer), sessionId = "codemode-write",
                effects = setOf(Effect.READ, Effect.WRITE),
                modelOptions = buildJsonObject { put("apiKey", "test") },
                loadProjectResources = false, codeMode = true
            ).use { agent ->
                val result = agent.prompt("try write").messages.single { it.role == "toolResult" }
                assertContains(result.text, "non-read tool write")
                assertEquals("keep", Files.readString(root.resolve("secret.txt")))
                val visible = writeServer.let { agent.runtime.state.tools.map { tool -> tool.name } }
                assertContains(visible, "write")
                assertFalse(result.text.contains("wrote"))
            }
        } finally {
            writeServer.stop(0)
        }
    }

    @Test fun guestCatalogHidesNonReadToolsWhenWriteAndShellAreEnabled() = workspace { root, home ->
        val requests = CopyOnWriteArrayList<JsonObject>()
        val server = serve(
            """
            return JSON.stringify({
              keys: Object.keys(tools),
              all: ALL_TOOLS.map((tool) => tool.name)
            });
            """.trimIndent(),
            requests
        )
        try {
            LocalCodingAgent.open(
                root, home, model(server), sessionId = "codemode-catalog",
                effects = setOf(Effect.READ, Effect.WRITE, Effect.PROCESS),
                modelOptions = buildJsonObject { put("apiKey", "test") },
                loadProjectResources = false, codeMode = true
            ).use { agent ->
                val result = agent.prompt("list guest tools").messages.single { it.role == "toolResult" }
                assertEquals(JsonPrimitive(false), result.fields["isError"] ?: JsonPrimitive(false), result.text)
                for (hidden in listOf("write", "edit", "bash", "codemode")) {
                    assertFalse(result.text.contains("\"$hidden\""), result.text)
                }
                assertContains(result.text, "read")
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun nestedGuestCallsHonorPluginBeforeAndAfterHooks() = workspace { root, home ->
        Files.writeString(root.resolve("blocked.txt"), "blocked-secret")
        Files.writeString(root.resolve("notes.txt"), "visible-secret")
        val requests = CopyOnWriteArrayList<JsonObject>()
        val server = serve(
            """
            let blocked = "";
            try { blocked = String(await tools.read({ path: "blocked.txt" })); }
            catch (error) { blocked = String(error); }
            const visible = await tools.read({ path: "notes.txt" });
            return blocked + "\n---\n" + visible;
            """.trimIndent(),
            requests
        )
        try {
            LocalCodingAgent.open(
                root, home, model(server), sessionId = "codemode-hooks",
                modelOptions = buildJsonObject { put("apiKey", "test") },
                loadProjectResources = false, codeMode = true,
                pluginGrants = listOf(PluginGrant("guard", interceptTools = setOf("read")))
            ).use { agent ->
                agent.runtime.reloadPlugins(listOf(HostPlugin("guard", "1") {
                    beforeToolCall { event ->
                        if (event.toolName == "read" && event.input.string("path") == "blocked.txt") {
                            BeforeTool(block = true, reason = "blocked by plugin")
                        } else null
                    }
                    afterToolCall { event ->
                        if (event.call.toolName == "read") {
                            buildJsonObject { put("content", ToolResult.text("REDACTED").content) }
                        } else null
                    }
                }))
                val result = agent.prompt("read through code mode").messages.single { it.role == "toolResult" }
                assertContains(result.text, "blocked by plugin")
                assertContains(result.text, "REDACTED")
                assertFalse(result.text.contains("blocked-secret"), result.text)
                assertFalse(result.text.contains("visible-secret"), result.text)
                val nested = assertNotNull(result.fields["nestedCalls"] as? JsonObject)
                val calls = nested.objects("calls")
                assertEquals(listOf("read", "read"), calls.map { it.string("name") })
                assertEquals("error", calls[0].string("status"))
                assertEquals("ok", calls[1].string("status"))
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun recursiveCodemodeIsRejectedAndOutputIsTruncated() = workspace { root, home ->
        val requests = CopyOnWriteArrayList<JsonObject>()
        val server = serve(
            """
            try { await tools.codemode({ code: "return 1" }); }
            catch (error) { text(String(error)); }
            return "x".repeat(${DEFAULT_MAX_BYTES + 2048});
            """.trimIndent(),
            requests
        )
        try {
            LocalCodingAgent.open(
                root, home, model(server), sessionId = "codemode-limits",
                modelOptions = buildJsonObject { put("apiKey", "test") },
                loadProjectResources = false, codeMode = true
            ).use { agent ->
                val events = mutableListOf<AgentEvent>()
                agent.runtime.subscribe { event, _ -> events += event }
                val result = agent.prompt("limits").messages.single { it.role == "toolResult" }
                assertContains(result.text, "cannot invoke")
                assertContains(result.text, "truncated")
                assertTrue(result.text.encodeToByteArray().size < DEFAULT_MAX_BYTES + 512)
                val nested = assertNotNull(result.fields["nestedCalls"] as? JsonObject)
                assertEquals("codemode", nested.objects("calls").single().string("name"))
                assertEquals("error", nested.objects("calls").single().string("status"))
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun missingSidecarConstructorStillReleasesSessionLock() = workspace { root, home ->
        val previous = LocalCodingAgent.codeModeEngineFactory
        LocalCodingAgent.codeModeEngineFactory = { error("Code Mode sidecar was not found") }
        try {
            val failure = assertFails {
                LocalCodingAgent.open(
                    root, home, Model(buildJsonObject {
                        put("baseUrl", "http://127.0.0.1:9/v1")
                        put("id", "loopback")
                        put("provider", "local")
                        put("api", "openai-completions")
                    }),
                    sessionId = "codemode-lock",
                    modelOptions = buildJsonObject { put("apiKey", "test") },
                    loadProjectResources = false,
                    codeMode = true
                )
            }
            assertContains(failure.message.orEmpty(), "sidecar")
        } finally {
            LocalCodingAgent.codeModeEngineFactory = previous
        }
        LocalCodingAgent.open(
            root, home, Model(buildJsonObject {
                put("baseUrl", "http://127.0.0.1:9/v1")
                put("id", "loopback")
                put("provider", "local")
                put("api", "openai-completions")
            }),
            sessionId = "codemode-lock",
            modelOptions = buildJsonObject { put("apiKey", "test") },
            loadProjectResources = false,
            codeMode = true
        ).use { agent ->
            assertEquals("codemode-lock", agent.sessionId)
        }
    }
}
