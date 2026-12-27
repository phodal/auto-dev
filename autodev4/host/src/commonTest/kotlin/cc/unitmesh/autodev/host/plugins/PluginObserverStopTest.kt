package cc.unitmesh.autodev.host.plugins

import cc.unitmesh.autodev.agent.AgentEvent
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionHost
import cc.unitmesh.autodev.host.Permission
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class PluginObserverStopTest {
    private val binding = ExecutionBinding("owner", "session", "local", "/work")
    private val model = Model("test", "local", "test")

    private fun host() = ExecutionHost(
        binding, SessionManager.inMemory(binding.workspace, binding.sessionId), model,
        ModelStream { _, _ -> Message.assistant(model, listOf(textBlock("done"))) },
        emptyList(), Authorizer { Permission.Allow },
        pluginGrants = listOf(PluginGrant("audit", observeEvents = true))
    )

    private fun tag(version: String, event: AgentEvent) = when (event) {
        AgentEvent.AgentStart -> "v$version:agent_start"
        is AgentEvent.AgentEnd -> "v$version:agent_end"
        else -> "v$version:other"
    }

    @Test fun stopReleasesHungObserverAndKeepsCleanupWithoutStaleEvents() = runTest(timeout = 8.seconds) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val pluginEvents = mutableListOf<String>()
        val renderer = mutableListOf<String>()
        val disposed = mutableListOf<String>()
        val runtime = host()
        runtime.subscribe { event, _ ->
            if (event is AgentEvent.AgentStart) renderer += "agent_start"
            if (event is AgentEvent.AgentEnd) renderer += "agent_end"
        }
        runtime.reloadPlugins(listOf(HostPlugin("audit", "1") {
            subscribe { event ->
                pluginEvents += tag("1", event)
                if (event is AgentEvent.AgentStart) {
                    entered.complete(Unit)
                    release.await()
                }
            }
            onDispose { disposed += "v1" }
        }))
        val pending = async { runtime.prompt("hang") }
        try {
            entered.await()
            runtime.reloadPlugins(listOf(HostPlugin("audit", "2") {
                subscribe { event -> pluginEvents += tag("2", event) }
                onDispose { disposed += "v2" }
            }))
            val attempt = assertNotNull(runtime.attempts.value)
            assertTrue(runtime.stop(attempt))
            val run = pending.await()
            assertTrue(run.aborted)
            assertTrue(run.messages.isNotEmpty())
            assertTrue(pluginEvents.contains("v1:agent_start"))
            assertTrue(pluginEvents.contains("v1:agent_end"))
            assertEquals(listOf("agent_start", "agent_end"), renderer)
            assertEquals(listOf("v1"), disposed)
            assertEquals("2", runtime.plugins.single().version)
            assertNull(runtime.attempts.value)
            assertNull(runtime.lastPluginError.value)
            assertFalse(runtime.stop(attempt))
            pluginEvents.clear()
            renderer.clear()
            val next = runtime.prompt("next")
            assertFalse(next.aborted)
            assertTrue(pluginEvents.none { it.startsWith("v1:") })
            assertTrue(pluginEvents.contains("v2:agent_start"))
            assertTrue(pluginEvents.contains("v2:agent_end"))
            runtime.close()
        } finally {
            release.complete(Unit)
            pending.cancel()
        }
    }
}
