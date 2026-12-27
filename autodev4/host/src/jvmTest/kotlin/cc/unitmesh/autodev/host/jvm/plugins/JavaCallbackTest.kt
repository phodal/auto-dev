package cc.unitmesh.autodev.host.jvm.plugins

import cc.unitmesh.autodev.agent.AgentEvent
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.host.*
import cc.unitmesh.autodev.host.plugins.PluginGrant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import kotlin.test.*

class JavaCallbackTest {
    private val binding = ExecutionBinding("owner", "session", "local", "/workspace")
    private val model = Model("fixture", "local", "test")
    private val schema = """{"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}"""
    private val args = buildJsonObject { put("name", "item") }

    private class FatalVmError : VirtualMachineError("vm fatal")

    private fun host(
        observe: Boolean = true, intercept: Set<String> = emptySet()
    ) = ExecutionHost(
        binding, SessionManager.inMemory(binding.workspace, binding.sessionId), model,
        ModelStream { request, _ ->
            if (request.messages.last().role == "toolResult") {
                Message.assistant(model, listOf(textBlock("done")))
            } else {
                val call = ToolCall("lookup-1", "lookup", args)
                Message.assistant(model, listOf(call.fields), StopReason.TOOL_USE)
            }
        },
        emptyList(), Authorizer { Permission.Allow },
        pluginGrants = listOf(PluginGrant("search", mapOf("lookup" to Effect.READ), observe, intercept))
    )

    private fun plugin(install: JavaExtensionApi.() -> Unit) = object : JavaExtension {
        override fun id() = "search"
        override fun version() = "2"
        override fun activate(api: JavaExtensionApi) = api.install()
    }.asHostPlugin()

    private suspend fun ExecutionHost.lookup() = prompt("search").messages.single { it.role == "toolResult" }

    @Test fun blockingConsumerKeepsSyncOrderAndPromptWaitsForAccept() = runBlocking {
        val host = host()
        val events = Collections.synchronizedList(mutableListOf<String>())
        val firstEntered = CompletableDeferred<Unit>()
        val firstRelease = CountDownLatch(1)
        val secondStarted = AtomicBoolean()
        host.reloadPlugins(listOf(plugin {
            on("agent_start") {
                events += "first"
                firstEntered.complete(Unit)
                firstRelease.await()
            }
            on("agent_start") {
                secondStarted.set(true)
                events += "second"
            }
            on("agent_end") { events += "end" }
        }))
        withTimeout(5000) {
            val run = async { host.prompt("order") }
            try {
                firstEntered.await()
                assertFalse(secondStarted.get())
                assertFalse(run.isCompleted)
                firstRelease.countDown()
                assertFalse(run.await().aborted)
            } finally {
                firstRelease.countDown()
                run.cancel()
            }
        }
        assertEquals(listOf("first", "second", "end"), events)
        host.close()
    }

    @Test fun stopInterruptsCooperativeConsumerThenCloseDisposes() = runBlocking {
        val host = host()
        val entered = CompletableDeferred<Unit>()
        val blocked = CountDownLatch(1)
        val interrupted = AtomicBoolean()
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val disposed = mutableListOf<String>()
        val renderer = mutableListOf<String>()
        host.subscribe { event, _ ->
            if (event is AgentEvent.AgentStart) renderer += "agent_start"
            if (event is AgentEvent.AgentEnd) renderer += "agent_end"
        }
        host.reloadPlugins(listOf(plugin {
            on("agent_start") { payload ->
                seen += Json.parseToJsonElement(payload).jsonObject.string("type").orEmpty()
                entered.complete(Unit)
                try {
                    blocked.await()
                } catch (wait: InterruptedException) {
                    interrupted.set(true)
                    Thread.currentThread().interrupt()
                }
            }
            on("agent_end") { seen += "agent_end" }
            onDispose { disposed += "v1" }
        }))
        withTimeout(5000) {
            val pending = async { host.prompt("hang") }
            try {
                entered.await()
                host.reloadPlugins(listOf(plugin {
                    on("agent_start") { seen += "v2" }
                    onDispose { disposed += "v2" }
                }))
                assertTrue(host.stop(assertNotNull(host.attempts.value)))
                val run = pending.await()
                assertTrue(run.aborted)
                assertTrue(interrupted.get())
                assertTrue(seen.contains("agent_end"))
                assertEquals(listOf("agent_start", "agent_end"), renderer)
                assertEquals(listOf("v1"), disposed)
                assertTrue(host.plugins.isNotEmpty())
                host.close()
                assertEquals(listOf("v1", "v2"), disposed)
            } finally {
                blocked.countDown()
                pending.cancel()
            }
        }
    }

    @Test fun callerCancellationInterruptsBlockedObserverAndReleasesTheHost() = runBlocking {
        val host = host()
        val entered = CompletableDeferred<Unit>()
        val blocked = CountDownLatch(1)
        val exited = AtomicBoolean()
        host.reloadPlugins(listOf(plugin {
            on("agent_start") {
                entered.complete(Unit)
                try {
                    blocked.await()
                } finally {
                    exited.set(true)
                }
            }
        }))
        withTimeout(5000) {
            val pending = async { host.prompt("cancel") }
            try {
                entered.await()
                pending.cancelAndJoin()
                assertTrue(exited.get())
                host.close()
            } finally {
                blocked.countDown()
                pending.cancel()
            }
        }
    }

    @Suppress("DEPRECATION")
    @Test fun pluginFailureKeepsCancellationAndFatalErrorsAndWrapsNonFatalErrors() {
        val cancelled = CancellationException("stop")
        assertSame(cancelled, pluginFailure(cancelled))
        val fatal = FatalVmError()
        assertSame(fatal, pluginFailure(fatal))
        val death = ThreadDeath()
        assertSame(death, pluginFailure(death))
        val kept = IllegalStateException("keep")
        assertSame(kept, pluginFailure(kept))
        val assertion = AssertionError("broken assert")
        val wrapped = pluginFailure(CompletionException(assertion))
        val isolated = assertIs<IllegalStateException>(wrapped)
        assertEquals("broken assert", isolated.message)
        assertSame(assertion, isolated.cause)
        val linkage = pluginFailure(NoClassDefFoundError("missing.Dep"))
        assertIs<IllegalStateException>(linkage)
        assertContains(linkage.message.orEmpty(), "missing.Dep")
        assertFailsWith<CancellationException> { callJava { throw cancelled } }
        assertFailsWith<FatalVmError> { callJava { throw fatal } }
        assertEquals("broken assert", assertFailsWith<IllegalStateException> { callJava { throw assertion } }.message)
    }

    @Test fun syncAndAsyncJavaToolErrorsBecomeToolFailuresAndTheHostStaysUsable() = runBlocking {
        val host = host()
        suspend fun checkError(expected: String, handler: JavaTool) {
            host.reloadPlugins(listOf(plugin { registerTool("lookup", "Look up", schema, Effect.READ, handler) }))
            val message = host.lookup()
            assertEquals(JsonPrimitive(true), message.fields["isError"])
            assertContains(message.text, expected)
            host.reloadPlugins(listOf(plugin {
                registerTool("lookup", "Look up", schema, Effect.READ) {
                    CompletableFuture.completedFuture(JavaToolCall.text("recovered"))
                }
            }))
            assertEquals("recovered", host.lookup().text)
        }
        checkError("inline failure") { error("inline failure") }
        checkError("sync assert") { throw AssertionError("sync assert") }
        checkError("missing.Dep") { throw NoClassDefFoundError("missing.Dep") }
        checkError("async assert") {
            CompletableFuture<String>().also { it.completeExceptionally(AssertionError("async assert")) }
        }
        checkError("async linkage") {
            CompletableFuture<String>().also {
                it.completeExceptionally(CompletionException(LinkageError("async linkage")))
            }
        }
        host.close()
    }

    @Test fun listenerAndHookAssertionErrorsFollowKotlinPluginDiagnostics() = runBlocking {
        val host = host(intercept = setOf("lookup"))
        var executed = 0
        host.reloadPlugins(listOf(plugin {
            on("agent_start") { throw AssertionError("observer assert") }
            registerTool("lookup", "Look up", schema, Effect.READ) {
                executed++
                CompletableFuture.completedFuture(JavaToolCall.text("ok"))
            }
        }))
        assertEquals("ok", host.lookup().text)
        assertEquals(1, executed)
        assertContains(assertNotNull(host.lastPluginError.value), "observer assert")

        host.reloadPlugins(listOf(plugin {
            onToolCall { throw AssertionError("preflight assert") }
            onToolResult { error("No result hooks for rejected calls") }
            registerTool("lookup", "Look up", schema, Effect.READ) {
                error("Blocked tool ran")
            }
        }))
        val blocked = host.lookup()
        assertEquals(JsonPrimitive(true), blocked.fields["isError"])
        assertContains(blocked.text, "preflight assert")
        assertContains(assertNotNull(host.lastPluginError.value), "tool_call")
        assertContains(host.lastPluginError.value.orEmpty(), "preflight assert")

        val seen = mutableListOf<String>()
        host.reloadPlugins(listOf(plugin {
            onToolResult { throw AssertionError("presentation assert") }
            onToolResult {
                seen.add("later")
                CompletableFuture.completedFuture(null)
            }
            registerTool("lookup", "Look up", schema, Effect.READ) {
                CompletableFuture.completedFuture(JavaToolCall.text("visible"))
            }
        }))
        assertEquals("visible", host.lookup().text)
        assertEquals(listOf("later"), seen)
        assertContains(assertNotNull(host.lastPluginError.value), "tool_result")
        assertContains(host.lastPluginError.value.orEmpty(), "presentation assert")
        host.close()
    }

    @Test fun asyncHookAssertionErrorFailsClosedAndFatalToolErrorsStillEscape() = runBlocking {
        val host = host(intercept = setOf("lookup"))
        host.reloadPlugins(listOf(plugin {
            onToolCall {
                CompletableFuture<String?>().also { it.completeExceptionally(AssertionError("async hook")) }
            }
            registerTool("lookup", "Look up", schema, Effect.READ) {
                error("Blocked tool ran")
            }
        }))
        val blocked = host.lookup()
        assertEquals(JsonPrimitive(true), blocked.fields["isError"])
        assertContains(blocked.text, "async hook")

        host.reloadPlugins(listOf(plugin {
            registerTool("lookup", "Look up", schema, Effect.READ) { throw FatalVmError() }
        }))
        assertFailsWith<FatalVmError> { host.prompt("search") }
        host.reloadPlugins(listOf(plugin {
            registerTool("lookup", "Look up", schema, Effect.READ) {
                CompletableFuture.completedFuture(JavaToolCall.text("after fatal"))
            }
        }))
        assertEquals("after fatal", host.lookup().text)
        host.close()
    }

    @Test fun activationAssertionErrorRollsBackAndCancellationStillReleasesJavaWork() = runBlocking {
        val host = host()
        val disposals = mutableListOf<String>()
        host.reloadPlugins(listOf(plugin {
            registerTool("lookup", "Look up", schema, Effect.READ) {
                CompletableFuture.completedFuture(JavaToolCall.text("stable"))
            }
            onDispose { disposals.add("stable") }
        }))
        val broken = object : JavaExtension {
            override fun id() = "search"
            override fun version() = "broken"
            override fun activate(api: JavaExtensionApi) {
                api.onDispose { disposals.add("rollback") }
                api.registerTool("lookup", "Look up", schema, Effect.READ) {
                    error("Broken tool ran")
                }
                throw AssertionError("activate assert")
            }
        }.asHostPlugin()
        val failure = assertFailsWith<IllegalStateException> { host.reloadPlugins(listOf(broken)) }
        assertEquals("activate assert", failure.message)
        assertEquals(listOf("rollback"), disposals)
        assertEquals("stable", host.lookup().text)

        val started = CompletableDeferred<JavaToolCall>()
        val future = CompletableFuture<String>()
        host.reloadPlugins(listOf(plugin {
            onDispose { disposals.add("pending") }
            registerTool("lookup", "Look up", schema, Effect.READ) {
                started.complete(it)
                future
            }
        }))
        withTimeout(5000) {
            val run = async { host.prompt("search") }
            val call = started.await()
            run.cancelAndJoin()
            assertTrue(call.isAborted)
            assertTrue(future.isCancelled)
        }
        host.close()
        assertEquals(listOf("rollback", "stable", "pending"), disposals)
    }
}
