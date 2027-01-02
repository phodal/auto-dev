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
import cc.unitmesh.autodev.durable.DurableBinding
import cc.unitmesh.autodev.durable.MemoryDurableStore
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.DurableRuntime
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionHost
import cc.unitmesh.autodev.host.Permission
import cc.unitmesh.autodev.host.Registration
import cc.unitmesh.autodev.host.STABLE_OPERATION_ATTEMPT
import cc.unitmesh.autodev.host.jvm.toolsFrom
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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

    @Test fun remoteWriteGoesThroughHostReceipts() = testApplication {
        val root = Files.createTempDirectory("worker-write")
        application { worker(root) }
        val env = RemoteExecutionEnv("remote-sandbox", "", client.config {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
        })
        val store = MemoryDurableStore { 1_000 }
        val binding = ExecutionBinding("owner", "session", "remote-sandbox", root.toString())
        val lease = store.acquire(binding.sessionId, "writer")
        val manager = SessionManager.inMemory(root.toString(), binding.sessionId)
        store.bind(
            lease,
            DurableBinding(binding.principal, binding.sessionId, binding.target, binding.workspace),
            manager.header,
        )
        manager.attachJournal(
            select = { leaf -> kotlinx.coroutines.runBlocking { store.commit(lease) { select(leaf) } } },
            write = { entry ->
                kotlinx.coroutines.runBlocking {
                    store.commit(lease) {
                        appendEntry(entry)
                        select(entry["id"].toString().trim('"'))
                    }
                }
            },
        )
        var authorized = 0
        val model = Model("fixture", "local", "test")
        val host = ExecutionHost(
            binding, manager, model,
            ModelStream { request, _ ->
                if (request.messages.last().role == "toolResult") {
                    Message.assistant(model, listOf(textBlock("wrote")))
                } else {
                    Message.assistant(
                        model,
                        listOf(
                            ToolCall(
                                "call-1", "write",
                                buildJsonObject {
                                    put("path", "note.txt")
                                    put("content", "from-host")
                                },
                            ).fields,
                        ),
                        StopReason.TOOL_USE,
                    )
                }
            },
            toolsFrom(env, setOf(Effect.WRITE)),
            Authorizer { authorized++; Permission.Allow },
            durable = DurableRuntime(store, lease),
        )
        val run = host.prompt("write")
        host.close()
        assertTrue(authorized > 0)
        assertEquals("wrote", run.messages.last().text)
        assertEquals("from-host", Files.readString(root.resolve("note.txt")))
        val receipt = store.lookupReceipt(binding.sessionId, STABLE_OPERATION_ATTEMPT, "call-1")
        assertTrue(receipt?.result != null)
        store.close()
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

    @Test fun cancelBeforeProcessRegistrationDoesNotStartTheCommand() = testApplication {
        val root = Files.createTempDirectory("worker-cancel")
        application { worker(root, allowShell = true) }
        val marker = root.resolve("started.txt")
        client.post("/v1/process/cancel") {
            contentType(ContentType.Application.Json)
            setBody("""{"callId":"call-1","invocationId":"invoke-1"}""")
        }
        val started = System.nanoTime()
        val response = client.post("/v1/process/run") {
            contentType(ContentType.Application.Json)
            setBody("""{"command":"echo started > started.txt; sleep 5","callId":"call-1","invocationId":"invoke-1"}""")
        }
        assertTrue(response.status != HttpStatusCode.OK, response.bodyAsText())
        assertTrue((System.nanoTime() - started) < 4_000_000_000L)
        assertTrue(Files.notExists(marker))
    }

    @Test fun cancellingOneInvocationLeavesAnotherCallIdRunning() = testApplication {
        val root = Files.createTempDirectory("worker-ids")
        application { worker(root, allowShell = true) }
        kotlinx.coroutines.coroutineScope {
            val first = async {
                client.post("/v1/process/run") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"command":"sleep 2; echo first","callId":"call-1","invocationId":"invoke-a"}""")
                }
            }
            delay(200)
            client.post("/v1/process/cancel") {
                contentType(ContentType.Application.Json)
                setBody("""{"callId":"call-1","invocationId":"invoke-b"}""")
            }
            val response = first.await()
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            assertTrue(response.bodyAsText().contains("first"))
        }
    }

    @Test fun commandOnlyProcessRequestsGetDistinctJournalIds() = testApplication {
        val root = Files.createTempDirectory("worker-command-only")
        val store = cc.unitmesh.autodev.durable.MemoryInvocationStore()
        application { worker(root, allowShell = true, invocations = store) }
        val first = client.post("/v1/process/run") {
            contentType(ContentType.Application.Json)
            setBody("""{"command":"echo one","sessionId":"sess-cmd","agentId":"agt-cmd"}""")
        }
        val second = client.post("/v1/process/run") {
            contentType(ContentType.Application.Json)
            setBody("""{"command":"echo two","sessionId":"sess-cmd","agentId":"agt-cmd"}""")
        }
        assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
        assertEquals(HttpStatusCode.OK, second.status, second.bodyAsText())
        val rows = store.listBySession("sess-cmd")
        assertEquals(2, rows.size, rows.toString())
        assertEquals(2, rows.map { it.invocationId }.toSet().size)
        assertTrue(rows.none { it.invocationId == "worker" })
    }

    @Test fun cancelledProcessIsRecordedAsCancelled() = testApplication {
        val root = Files.createTempDirectory("worker-cancel-state")
        val store = cc.unitmesh.autodev.durable.MemoryInvocationStore()
        application { worker(root, allowShell = true, invocations = store) }
        kotlinx.coroutines.coroutineScope {
            val running = async {
                client.post("/v1/process/run") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"command":"sleep 20","callId":"call-cancel","invocationId":"inv-cancel"}""")
                }
            }
            delay(200)
            client.post("/v1/process/cancel") {
                contentType(ContentType.Application.Json)
                setBody("""{"callId":"call-cancel","invocationId":"inv-cancel"}""")
            }
            running.await()
        }
        val row = store.get("inv-cancel")
        assertEquals(cc.unitmesh.autodev.durable.InvocationState.CANCELLED, row?.state)
    }

    @Test fun secondOperationCannotFinishAnotherRunningInvocation() = testApplication {
        val root = Files.createTempDirectory("worker-id-owner")
        Files.writeString(root.resolve("note.txt"), "from-worker")
        val store = cc.unitmesh.autodev.durable.MemoryInvocationStore()
        application { worker(root, allowShell = true, invocations = store) }
        kotlinx.coroutines.coroutineScope {
            val running = async {
                client.post("/v1/process/run") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"command":"sleep 2","callId":"call-owner","invocationId":"inv-owner"}""")
                }
            }
            delay(150)
            val stolen = client.post("/v1/files/read") {
                contentType(ContentType.Application.Json)
                setBody("""{"path":"note.txt","callId":"read-owner","invocationId":"inv-owner"}""")
            }
            assertTrue(stolen.status != HttpStatusCode.OK, stolen.bodyAsText())
            running.await()
        }
        assertEquals(cc.unitmesh.autodev.durable.InvocationState.COMPLETED, store.get("inv-owner")?.state)
        assertEquals("process.run", store.get("inv-owner")?.kind)
    }
}
