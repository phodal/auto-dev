package cc.unitmesh.autodev.host.jvm.plugins

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.host.*
import cc.unitmesh.autodev.host.plugins.PluginGrant
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.function.Consumer
import kotlin.test.*

class JavaExtensionTest {
    private val binding = ExecutionBinding("owner", "session", "local", "/workspace")
    private val model = Model("fixture", "local", "test")
    private val schema = """{"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}"""
    private val args = buildJsonObject { put("name", "a\"b\n\u2603") }

    private fun host(
        observe: Boolean = true, intercept: Set<String> = emptySet(),
        authorize: Authorizer = Authorizer { Permission.Allow }
    ) =
        ExecutionHost(
            binding, SessionManager.inMemory(binding.workspace, binding.sessionId), model,
            ModelStream { request, _ ->
                if (request.messages.last().role == "toolResult") {
                    Message.assistant(model, listOf(textBlock("done")))
                } else {
                    val call = ToolCall("lookup-1", "lookup", args)
                    Message.assistant(model, listOf(call.fields), StopReason.TOOL_USE)
                }
            },
            emptyList(), authorize,
            pluginGrants = listOf(PluginGrant("search", mapOf("lookup" to Effect.READ), observe, intercept))
        )

    private fun plugin(install: JavaExtensionApi.() -> Unit) = object : JavaExtension {
        override fun id() = "search"
        override fun version() = "2"
        override fun activate(api: JavaExtensionApi) = api.install()
    }.asHostPlugin()

    private suspend fun ExecutionHost.lookup() = prompt("search").messages.single { it.role == "toolResult" }

    @Test fun javaInterceptorsMayModifyInputBeforeApprovalAndReplaceTheResult() = runBlocking {
        var approved: JsonObject? = null
        val runtime = host(intercept = setOf("lookup")) {
            approved = it.arguments
            Permission.Allow
        }
        val input = """{"name":"reviewed"}"""
        val events = mutableListOf<JsonObject>()
        val extension = plugin {
            onToolCall { event ->
                events.add(Json.parseToJsonElement(event).jsonObject)
                CompletableFuture.completedFuture("""{"input":$input}""")
            }
            onToolCall { fail("Removed before use") }.run()
            onToolResult { event ->
                events.add(Json.parseToJsonElement(event).jsonObject)
                CompletableFuture.completedFuture(JavaToolCall.text("complete"))
            }
            registerTool("lookup", "Lookup", schema, Effect.READ) { call ->
                assertEquals(input, call.argumentsJson)
                CompletableFuture.completedFuture(JavaToolCall.text("raw result"))
            }
        }
        runtime.reloadPlugins(listOf(extension))
        assertEquals("complete", runtime.lookup().text)
        assertEquals(Json.parseToJsonElement(input).jsonObject, approved)
        assertEquals(listOf("tool_call", "tool_result"), events.map { it.string("type") })
        assertEquals(args, events.first()["input"])
        assertEquals(approved, events.last()["input"])
        assertEquals("raw result", contentText(events.last().getValue("content")))
        runtime.close()
        val unauthorized = host()
        assertFailsWith<IllegalArgumentException> { unauthorized.reloadPlugins(listOf(extension)) }
        unauthorized.close()
    }

    @Test fun crossThreadUpdatesAndFullResultsReachSubscribersInOrder() = runBlocking {
        val host = host()
        val events = mutableListOf<JsonObject>()
        val started = CompletableDeferred<JavaToolCall>()
        val result = CompletableFuture<String>()
        val firstUpdate = CompletableDeferred<Unit>()
        val listener = Consumer<String> {
            events.add(Json.parseToJsonElement(it).jsonObject)
            firstUpdate.complete(Unit)
        }
        val handle = host.reloadPlugins(listOf(plugin {
            assertEquals(this@JavaExtensionTest.binding, binding)
            val unsubscribe = on("tool_execution_update", listener)
            on("tool_execution_update", listener)
            unsubscribe.run()
            unsubscribe.run()
            on("tool_execution_end", listener)
            registerTool("lookup", "Look up", schema, Effect.READ) {
                started.complete(it)
                result
            }
        }))
        withTimeout(5000) {
            val run = async { host.lookup() }
            val call = started.await()
            assertEquals("lookup-1", call.id)
            assertEquals(args, Json.parseToJsonElement(call.argumentsJson))
            assertFalse(call.isAborted)
            val full = """{"content":[{"type":"text","text":"found"}],"details":{"count":1},"structuredContent":[1],"isError":true,"terminate":true}"""
            withContext(Dispatchers.Default) {
                call.update(JavaToolCall.text(args.string("name")!!))
                firstUpdate.await()
                call.update(JavaToolCall.text("second"))
                result.complete(full)
                call.update(JavaToolCall.text("late"))
            }
            val message = run.await()
            assertEquals("found", message.text)
            assertEquals(JsonPrimitive(true), message.fields["isError"])
            assertEquals(listOf("tool_execution_update", "tool_execution_update", "tool_execution_end"),
                events.map { it.string("type") })
            assertEquals(listOf(args.string("name"), "second"),
                events.take(2).map { contentText(it.getValue("partialResult").jsonObject.getValue("content")) })
            assertEquals(Json.parseToJsonElement(full), events.last()["result"])
        }
        assertTrue(handle.dispose())
        host.close()
    }

    @Test fun failedHandlersAndInvalidJsonBecomeToolErrors() = runBlocking {
        val host = host()
        suspend fun checkError(expected: String, handler: JavaTool) {
            host.reloadPlugins(listOf(plugin { registerTool("lookup", "Look up", schema, Effect.READ, handler) }))
            val message = host.lookup()
            assertEquals(JsonPrimitive(true), message.fields["isError"])
            assertContains(message.text, expected)
        }
        checkError("inline failure") { error("inline failure") }
        checkError("stage failure") {
            CompletableFuture<String>().also {
                it.completeExceptionally(CompletionException(IllegalStateException("stage failure")))
            }
        }
        checkError("Operation aborted") { CompletableFuture<String>().also { it.cancel(false) } }
        checkError("Operation aborted") { CompletableFuture<String>().also { it.cancel(false) }.minimalCompletionStage() }
        checkError("content array") { CompletableFuture.completedFuture("""{"content":false}""") }
        val pending = CompletableFuture<String>()
        checkError("content array") { it.update("[]"); pending }
        assertTrue(pending.isCancelled)
        host.close()
    }

    @Test fun abortAndCallerCancellationBothCancelOutstandingWork() = runBlocking {
        for (stop in listOf(true, false)) {
            val host = host()
            val started = CompletableDeferred<JavaToolCall>()
            val future = CompletableFuture<String>()
            val updates = mutableListOf<String>()
            host.reloadPlugins(listOf(plugin {
                on("tool_execution_update") { updates.add(it) }
                registerTool("lookup", "Look up", schema, Effect.READ) {
                    started.complete(it)
                    future
                }
            }))
            withTimeout(5000) {
                val run = async { host.prompt("search") }
                val call = started.await()
                if (stop) {
                    assertTrue(host.stop(assertNotNull(host.attempts.value)))
                    assertTrue(run.await().aborted)
                } else {
                    run.cancelAndJoin()
                }
                assertTrue(call.isAborted)
                assertTrue(future.isCancelled)
                call.update(JavaToolCall.text("late"))
                assertTrue(updates.isEmpty())
            }
            host.close()
        }
    }

    @Test fun grantsAuthorizationAndActivationLifetimeAreEnforced() = runBlocking {
        val operations = mutableListOf<Operation>()
        val host = host(observe = false, authorize = Authorizer {
            operations.add(it)
            Permission.Deny("denied by host")
        })
        val disposals = mutableListOf<String>()
        val handler = JavaTool { fail("Unauthorized handler execution") }
        assertFailsWith<IllegalArgumentException> {
            host.reloadPlugins(listOf(plugin {
                onDispose { disposals.add("rollback") }
                registerTool("lookup", "Look up", schema, Effect.PROCESS, handler)
            }))
        }
        assertFailsWith<IllegalArgumentException> { host.reloadPlugins(listOf(plugin { on("agent_start") {} })) }
        assertFailsWith<IllegalArgumentException> {
            host.reloadPlugins(listOf(plugin { registerTool("lookup", "Look up", "[]", Effect.READ, handler) }))
        }
        lateinit var api: JavaExtensionApi
        host.reloadPlugins(listOf(plugin {
            api = this
            registerTool("lookup", "Look up", schema, Effect.READ, handler)
            onDispose { disposals.add("close") }
        }))
        assertFailsWith<IllegalStateException> { api.onDispose { fail("late install") } }
        assertEquals("denied by host", host.lookup().text)
        assertEquals("search@2", operations.single().version)
        assertEquals(args, operations.single().arguments)
        host.close()
        host.close()
        assertEquals(listOf("rollback", "close"), disposals)
    }
}
