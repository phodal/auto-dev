package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.host.*
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*

class LocalCodingAgentTest {
    private fun workspace(test: suspend (root: Path, home: Path) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("autodev3-host-").toRealPath()
        try {
            withTimeout(30_000) { test(Files.createDirectory(dir.resolve("repo")), dir.resolve("sessions")) }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun response(index: Int): String {
        val reply = when (index) {
            0 -> "read" to """{"path":"data.txt"}"""
            1 -> "edit" to """{"path":"data.txt","edits":[{"oldText":"old","newText":"new"}]}"""
            2 -> "bash" to """{"command":"cat data.txt"}"""
            else -> null
        }
        val json = buildJsonObject {
            putJsonArray("choices") {
                addJsonObject {
                    put("index", 0)
                    put("finish_reason", if (reply != null) "tool_calls" else "stop")
                    putJsonObject("delta") {
                        if (reply == null) put("content", "Finished")
                        else putJsonArray("tool_calls") {
                            addJsonObject {
                                put("index", 0)
                                put("id", "call-$index")
                                put("type", "function")
                                putJsonObject("function") {
                                    put("name", reply.first)
                                    put("arguments", reply.second)
                                }
                            }
                        }
                    }
                }
            }
        }
        return "data: $json\n\ndata: [DONE]\n\n"
    }

    @Test fun loopbackProviderDrivesRealFilesAndShellThenReopensWithoutReplaying() = workspace { root, home ->
        if (!Files.isExecutable(Path.of("/bin/bash"))) return@workspace
        val file = root.resolve("data.txt")
        Files.writeString(file, "\uFEFFold\r\nsecond\r\n")
        val project = Files.createDirectories(root.resolve(".autodev3"))
        Files.writeString(Files.createDirectory(project.resolve("prompts")).resolve("change.md"), "Edit $1")
        val requests = CopyOnWriteArrayList<JsonObject>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { connection ->
            connection.use { exchange ->
                val body = exchange.requestBody.readAllBytes().decodeToString()
                requests += Json.parseToJsonElement(body).jsonObject
                val data = response(requests.size - 1).encodeToByteArray()
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, data.size.toLong())
                exchange.responseBody.write(data)
            }
        }
        server.start()
        try {
            val model = Model(buildJsonObject {
                put("baseUrl", "http://127.0.0.1:${server.address.port}/v1")
                put("id", "loopback")
                put("provider", "local")
                put("api", "openai-completions")
            })
            val actual = mutableListOf<Operation>()
            val events = mutableListOf<AgentEvent>()
            val options = buildJsonObject { put("apiKey", "in-memory-test-secret") }
            LocalCodingAgent.open(
                root, home, model, sessionId = "durable", effects = Effect.entries.toSet(),
                authorizer = Authorizer { operation -> actual.add(operation); Permission.Allow },
                modelOptions = options
            ).use { agent ->
                agent.runtime.subscribe { event, _ -> events += event }
                val run = agent.prompt("/change data.txt")
                assertEquals("Finished", run.messages.last().text)
                assertEquals(4, requests.size)
                assertEquals(listOf("read", "edit", "bash"), actual.map { it.toolName })
                assertTrue(actual.all { it.key.attemptId == run.attempt.id })
                assertEquals("Edit data.txt", run.messages.first { it.role == "user" }.text)
                assertEquals("\uFEFFnew\r\nsecond\r\n", Files.readString(file))
                assertContains(requests[1].objects("messages").last().string("content").orEmpty(), "old")
                assertContains(requests[3].objects("messages").last().string("content").orEmpty(), "new")
                assertEquals(3, events.filterIsInstance<AgentEvent.ToolEnd>().count { !it.outcome.isError })
                assertIs<AgentEvent.AgentEnd>(events.last())
                assertIs<Receipt.Completed>(agent.runtime.receipts.lookup(actual[1]))
                assertEquals(Receipt.Missing, agent.runtime.receipts.lookup(actual[0]))
            }
            val saved = Files.readString(home.resolve("durable/session.jsonl"))
            assertFalse(saved.contains("in-memory-test-secret"))
            Files.writeString(file, "external change")
            LocalCodingAgent.open(root, home, model, sessionId = "durable").use { agent ->
                assertIs<Receipt.Completed>(agent.runtime.receipts.lookup(actual.last()))
                assertEquals("Finished", agent.runtime.state.messages.last().text)
                assertEquals("Finished", agent.prompt("Continue").messages.last().text)
                assertEquals(5, requests.size)
                assertTrue(requests.last().objects("tools").none { it.getValue("function").jsonObject.string("name") == "bash" })
                assertEquals("external change", Files.readString(file))
            }
            assertFailsWith<IllegalArgumentException> {
                LocalCodingAgent.open(root, home, model, sessionId = "durable", principal = "someone-else").close()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun sqliteBackendRunsTheSameHostToolLoopAndReopensWithoutReplaying() = workspace { root, home ->
        if (!Files.isExecutable(Path.of("/bin/bash"))) return@workspace
        val file = root.resolve("data.txt")
        Files.writeString(file, "\uFEFFold\r\nsecond\r\n")
        val project = Files.createDirectories(root.resolve(".autodev3"))
        Files.writeString(Files.createDirectory(project.resolve("prompts")).resolve("change.md"), "Edit $1")
        val requests = CopyOnWriteArrayList<JsonObject>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { connection ->
            connection.use { exchange ->
                val body = exchange.requestBody.readAllBytes().decodeToString()
                requests += Json.parseToJsonElement(body).jsonObject
                val data = response(requests.size - 1).encodeToByteArray()
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, data.size.toLong())
                exchange.responseBody.write(data)
            }
        }
        server.start()
        try {
            val model = Model(buildJsonObject {
                put("baseUrl", "http://127.0.0.1:${server.address.port}/v1")
                put("id", "loopback")
                put("provider", "local")
                put("api", "openai-completions")
            })
            val actual = mutableListOf<Operation>()
            val options = buildJsonObject { put("apiKey", "in-memory-test-secret") }
            LocalCodingAgent.open(
                root, home, model, sessionId = "durable", effects = Effect.entries.toSet(),
                authorizer = Authorizer { operation -> actual.add(operation); Permission.Allow },
                modelOptions = options, storage = SessionStorage.SQLITE,
            ).use { agent ->
                val run = agent.prompt("/change data.txt")
                assertEquals("Finished", run.messages.last().text)
                assertEquals(listOf("read", "edit", "bash"), actual.map { it.toolName })
                assertEquals("\uFEFFnew\r\nsecond\r\n", Files.readString(file))
                assertIs<Receipt.Completed>(agent.runtime.receipts.lookup(actual[1]))
            }
            assertTrue(Files.isRegularFile(home.resolve("autodev.sqlite")))
            assertFalse(Files.exists(home.resolve("durable/session.jsonl")))
            LocalCodingAgent.open(
                root, home, model, sessionId = "durable", storage = SessionStorage.SQLITE, createIfMissing = false,
            ).use { agent ->
                assertIs<Receipt.Completed>(agent.runtime.receipts.lookup(actual[1]))
                assertEquals("Finished", agent.runtime.state.messages.last().text)
                assertEquals("Finished", agent.prompt("Continue").messages.last().text)
                assertEquals(5, requests.size)
                assertTrue(requests.last().objects("tools").none { it.getValue("function").jsonObject.string("name") == "bash" })
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun unknownIntentsSurviveRestartAndCannotBeReusedForDifferentArguments() = workspace { root, home ->
        val binding = ExecutionBinding("owner", "audit1", "local", root.toString())
        val operation = Operation(
            binding, OperationKey("audit1", "a1", "c1"), "edit", "1", Effect.WRITE,
            buildJsonObject { put("path", "original") }
        )
        SessionDirectory.open(home, binding).use { directory ->
            assertEquals(Receipt.Missing, directory.receipts.claim(operation))
            assertFailsWith<OverlappingFileLockException> { SessionDirectory.open(home, binding).close() }
        }
        SessionDirectory.open(home, binding).use { directory ->
            assertEquals(Receipt.Unknown, directory.receipts.claim(operation))
            val other = operation.copy(arguments = buildJsonObject { put("path", "different") })
            assertEquals(Receipt.Conflict, directory.receipts.claim(other))
            assertFailsWith<IllegalStateException> { directory.receipts.complete(other, ToolResult.text("bad")) }
            directory.receipts.complete(operation, ToolResult.text("confirmed"))
        }
        SessionDirectory.open(home, binding).use { directory ->
            assertEquals(Receipt.Completed(ToolResult.text("confirmed")), directory.receipts.claim(operation))
            assertEquals(Receipt.Conflict, directory.receipts.claim(operation.copy(version = "2")))
        }
    }

    @Test fun rootAndExpectedContentsAreCheckedBeforeReplace() = workspace { root, home ->
        val files = JvmFileOperations(root)
        val operation = OperationContext("test", AbortSignal())
        val outside = Files.createDirectories(home).resolve("outside")
        Files.writeString(outside, "keep")
        assertFailsWith<IllegalArgumentException> { files.read("../sessions/outside", operation) }
        assertFailsWith<IllegalArgumentException> { files.write(outside.toString(), "no", null, operation) }
        if (java.io.File.separatorChar == '/') {
            Files.createSymbolicLink(root.resolve("link"), home)
            assertFailsWith<IllegalArgumentException> { files.write("link/outside", "no", null, operation) }
            assertFailsWith<IllegalArgumentException> { files.read("link/outside", operation) }
        }
        assertEquals("keep", Files.readString(outside))
        files.write("nested/target", "first", null, operation)
        assertFailsWith<IllegalStateException> { files.write("nested/target", "lost", "stale", operation) }
        assertEquals("first", files.read("nested/target", operation))
        operation.signal.abort()
        assertFailsWith<IllegalStateException> { files.write("nested/target", "aborted", "first", operation) }
        assertEquals("first", Files.readString(root.resolve("nested/target")))
    }
}
