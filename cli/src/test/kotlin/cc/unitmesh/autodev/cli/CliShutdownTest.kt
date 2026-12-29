package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionHost
import cc.unitmesh.autodev.host.Permission
import cc.unitmesh.autodev.host.plugins.HostPlugin
import cc.unitmesh.autodev.host.plugins.PluginGrant
import cc.unitmesh.autodev.host.plugins.PluginScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CliShutdownTest {
    private val model = Model("offline", "autodev3", "offline")

    private fun host(sessionId: String) = ExecutionHost(
        ExecutionBinding("owner", sessionId, "local-jvm", "/workspace"),
        SessionManager.inMemory("/workspace", sessionId),
        model,
        ModelStream { _, _ -> error("Offline command execution cannot send model requests") },
        emptyList(),
        Authorizer { Permission.Allow },
        pluginGrants = listOf(PluginGrant("ops", commands = setOf("hang", "echo"))),
    )

    private fun plugin(install: PluginScope.() -> Unit) = HostPlugin("ops", "1") { install() }

    @Test fun haltStopsOnlyTheBoundAttemptThenCloses() = runBlocking {
        withTimeout(5_000) {
            val runtime = host("one")
            val other = host("two")
            val started = CompletableDeferred<Unit>()
            val aborted = CompletableDeferred<Boolean>()
            val otherStarted = CompletableDeferred<Unit>()
            val otherHold = CompletableDeferred<Unit>()
            runtime.reloadPlugins(listOf(plugin {
                command("hang", "Hang") { call ->
                    started.complete(Unit)
                    try {
                        call.signal.awaitAbort()
                        "stopped"
                    } finally {
                        aborted.complete(call.signal.aborted)
                    }
                }
                command("echo", "Echo") { call -> call.args }
            }))
            other.reloadPlugins(listOf(plugin {
                command("hang", "Hang") {
                    otherStarted.complete(Unit)
                    otherHold.await()
                    "other"
                }
                command("echo", "Echo") { call -> call.args }
            }))
            val shutdown = CliShutdown(runtime, timeoutMs = 1_000)
            val pending = async { runCatching { runtime.invokeCommand("hang") } }
            val otherPending = async { other.invokeCommand("hang") }
            try {
                started.await()
                otherStarted.await()
                withContext(Dispatchers.Default) { shutdown.halt() }
                assertTrue(aborted.await())
                val failure = assertFailsWith<cc.unitmesh.autodev.agent.ToolExecutionRefused> { pending.await().getOrThrow() }
                assertContains(failure.message.orEmpty(), "aborted")
                assertFailsWith<IllegalStateException> { runtime.invokeCommand("echo", "late") }
                assertEquals("two", other.binding.sessionId)
                assertFalse(otherPending.isCompleted)
                assertNotNull(other.attempts.value)
                otherHold.complete(Unit)
                assertEquals("other", otherPending.await())
                other.close()
            } finally {
                otherHold.complete(Unit)
                runCatching { otherPending.await() }
                runCatching { other.close() }
            }
        }
    }

    @Test fun haltIsBoundedWhenTheCommandIgnoresAbort() = runBlocking {
        withTimeout(5_000) {
            val runtime = host("slow")
            val started = CompletableDeferred<Unit>()
            runtime.reloadPlugins(listOf(plugin {
                command("hang", "Hang") {
                    started.complete(Unit)
                    withContext(NonCancellable) { delay(800) }
                    "late"
                }
                command("echo", "Echo") { "echo" }
            }))
            val shutdown = CliShutdown(runtime, timeoutMs = 250)
            val pending = async { runCatching { runtime.invokeCommand("hang") } }
            started.await()
            val began = System.nanoTime()
            withContext(Dispatchers.Default) { shutdown.halt() }
            val elapsedMs = (System.nanoTime() - began) / 1_000_000
            assertTrue(elapsedMs < 2_000, "halt hung for ${elapsedMs}ms")
            pending.await()
            runtime.close()
        }
    }

    @Test fun aBlockedDisposerDoesNotHoldTheShutdownHook() = runBlocking {
        val runtime = host("blocked")
        val release = java.util.concurrent.CountDownLatch(1)
        val closed = CompletableDeferred<Unit>()
        runtime.reloadPlugins(listOf(plugin {
            onDispose {
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                closed.complete(Unit)
            }
        }))
        try {
            val started = System.nanoTime()
            CliShutdown(runtime, timeoutMs = 150).halt()
            assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
            assertFalse(closed.isCompleted)
        } finally {
            release.countDown()
        }
        withTimeout(2_000) { closed.await() }
    }

    @Test fun haltStopsAndClosesEveryAttachedHost() = runBlocking<Unit> {
        withTimeout(5_000) {
            val first = host("one")
            val second = host("two")
            val firstStarted = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val firstAborted = CompletableDeferred<Boolean>()
            val secondAborted = CompletableDeferred<Boolean>()
            first.reloadPlugins(listOf(plugin {
                command("hang", "Hang") { call ->
                    firstStarted.complete(Unit)
                    try {
                        call.signal.awaitAbort()
                        "stopped"
                    } finally {
                        firstAborted.complete(call.signal.aborted)
                    }
                }
                command("echo", "Echo") { call -> call.args }
            }))
            second.reloadPlugins(listOf(plugin {
                command("hang", "Hang") { call ->
                    secondStarted.complete(Unit)
                    try {
                        call.signal.awaitAbort()
                        "stopped"
                    } finally {
                        secondAborted.complete(call.signal.aborted)
                    }
                }
                command("echo", "Echo") { call -> call.args }
            }))
            val shutdown = CliShutdown(first, timeoutMs = 1_000)
            shutdown.attach(second.cliShutdownTarget())
            val firstPending = async { runCatching { first.invokeCommand("hang") } }
            val secondPending = async { runCatching { second.invokeCommand("hang") } }
            firstStarted.await()
            secondStarted.await()
            withContext(Dispatchers.Default) { shutdown.halt() }
            assertTrue(firstAborted.await())
            assertTrue(secondAborted.await())
            assertFailsWith<cc.unitmesh.autodev.agent.ToolExecutionRefused> { firstPending.await().getOrThrow() }
            assertFailsWith<cc.unitmesh.autodev.agent.ToolExecutionRefused> { secondPending.await().getOrThrow() }
            assertFailsWith<IllegalStateException> { first.invokeCommand("echo", "late") }
            assertFailsWith<IllegalStateException> { second.invokeCommand("echo", "late") }
        }
    }

    @Test fun holdWithoutMainClosesTheHostAndLeavesNoHookOwner() = runBlocking<Unit> {
        val runtime = host("embedded")
        runtime.reloadPlugins(listOf(plugin {
            command("echo", "Echo") { call -> call.args }
            command("hang", "Hang") { "hang" }
        }))
        assertEquals("ok", runtime.invokeCommand("echo", "ok"))
        CliShutdown().hold(runtime.cliShutdownTarget()).close()
        assertFailsWith<IllegalStateException> { runtime.invokeCommand("echo", "late") }
    }

    @Test fun releaseClosesAnIdleHostAndRemovesTheHook() = runBlocking<Unit> {
        val runtime = host("idle")
        runtime.reloadPlugins(listOf(plugin {
            command("echo", "Echo") { call -> call.args }
            command("hang", "Hang") { "hang" }
        }))
        assertEquals("ok", runtime.invokeCommand("echo", "ok"))
        val shutdown = CliShutdown(runtime)
        shutdown.install()
        shutdown.release()
        shutdown.release()
        assertFailsWith<IllegalStateException> { runtime.invokeCommand("echo", "late") }
    }
}
