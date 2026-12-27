package cc.unitmesh.autodev.host.plugins

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.ToolDeclaration
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionHost
import cc.unitmesh.autodev.host.Permission
import cc.unitmesh.autodev.host.Registration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginCommandTest {
    private val model = Model("fixture", "local", "test")
    private val binding = ExecutionBinding("owner", "session", "laptop", "/work")
    private val grant = PluginGrant("ops", commands = setOf("inspect", "wait", "fail"))

    private fun host(
        grants: List<PluginGrant> = listOf(grant),
        tools: List<Registration> = emptyList(),
        respond: suspend (String) -> String = { "model:$it" }
    ) = ExecutionHost(
        binding, SessionManager.inMemory(binding.workspace, binding.sessionId), model,
        ModelStream { request, _ ->
            Message.assistant(model, listOf(textBlock(respond(request.messages.last().text))))
        },
        tools, Authorizer { Permission.Allow }, pluginGrants = grants
    )

    private fun plugin(
        version: String = "1",
        id: String = "ops",
        install: PluginScope.() -> Unit
    ) = HostPlugin(id, version, install = install)

    @Test fun explicitInvokeListsDescriptorsAndLeavesPromptAndToolsAlone() = runTest {
        var invoked = 0
        var seenPrompt = ""
        val runtime = host(respond = { seenPrompt = it; "ok" })
        runtime.reloadPlugins(listOf(plugin {
            command("inspect", "Inspect the workspace") { call ->
                invoked++
                assertEquals("src/Main.kt", call.args)
                assertEquals(binding, call.binding)
                assertEquals(assertNotNull(runtime.attempts.value).id, call.attemptId)
                assertFalse(call.signal.aborted)
                "listed"
            }
        }))
        assertEquals(
            listOf(PluginCommandDescriptor("inspect", "Inspect the workspace", "ops", "1")),
            runtime.commands
        )
        assertTrue(runtime.state.tools.none { it.name == "inspect" })
        assertEquals("listed", runtime.invokeCommand("inspect", "src/Main.kt"))
        assertEquals(1, invoked)
        assertTrue(runtime.state.messages.isEmpty())
        assertEquals("ok", runtime.prompt("/inspect src/Main.kt").messages.last().text)
        assertEquals("/inspect src/Main.kt", seenPrompt)
        assertEquals(1, invoked)
        runtime.close()
    }

    @Test fun commandNamesRejectWhitespaceSlashesAndOtherSeparators() = runTest {
        val runtime = host()
        for (name in listOf("", " ", "inspect file", "/inspect", "inspect/file", "a\\b", "inspect\n", "inspect:1", "@inspect")) {
            assertFailsWith<IllegalArgumentException>(name) { PluginGrant("ops", commands = setOf(name)) }
            assertFailsWith<IllegalArgumentException>(name) {
                runtime.reloadPlugins(listOf(plugin { command(name, "bad") { "no" } }))
            }
            assertFailsWith<IllegalArgumentException>(name) { runtime.invokeCommand(name) }
        }
        assertTrue(runtime.commands.isEmpty())
        runtime.close()
    }

    @Test fun commandsNeedASeparateGrantAndCopiedNamesCannotBeWidened() = runTest {
        val names = mutableSetOf("inspect")
        val runtime = host(listOf(PluginGrant("ops", commands = names), PluginGrant("audit", observeEvents = true)))
        names.add("wait")
        assertFailsWith<IllegalArgumentException> {
            runtime.reloadPlugins(listOf(plugin { command("wait", "Wait") { "no" } }))
        }
        assertFailsWith<IllegalArgumentException> {
            runtime.reloadPlugins(listOf(HostPlugin("audit", "1") { command("inspect", "Inspect") { "no" } }))
        }
        val toolsOnly = host(listOf(PluginGrant("ops", mapOf("inspect" to Effect.READ))))
        assertFailsWith<IllegalArgumentException> {
            toolsOnly.reloadPlugins(listOf(plugin { command("inspect", "Inspect") { "no" } }))
        }
        runtime.reloadPlugins(listOf(plugin { command("inspect", "Inspect") { call -> call.args } }))
        assertEquals("ok", runtime.invokeCommand("inspect", "ok"))
        runtime.close()
        toolsOnly.close()
    }

    @Test fun duplicateCommandsAndFailedReloadsKeepTheOriginalGraph() = runTest {
        val runtime = host(listOf(grant, PluginGrant("extra", commands = setOf("inspect"))))
        val original = runtime.reloadPlugins(listOf(plugin("old") {
            command("inspect", "Old inspect") { "old" }
        }))
        assertFailsWith<IllegalArgumentException> {
            runtime.reloadPlugins(listOf(
                plugin("new") { command("inspect", "New inspect") { "new" } },
                HostPlugin("extra", "1") { command("inspect", "Other inspect") { "other" } }
            ))
        }
        assertFailsWith<IllegalArgumentException> {
            runtime.reloadPlugins(listOf(plugin("dup") {
                command("inspect", "First") { "first" }
                command("inspect", "Second") { "second" }
            }))
        }
        assertEquals(listOf(PluginCommandDescriptor("inspect", "Old inspect", "ops", "old")), runtime.commands)
        assertEquals("old", runtime.invokeCommand("inspect"))
        assertTrue(original.dispose())
        runtime.close()
    }

    @Test fun handlerErrorsAbortRevokeAndExpiredScopesStayClosed() = runTest {
        val started = CompletableDeferred<Unit>()
        val runtime = host()
        lateinit var stale: PluginScope
        val handle = runtime.reloadPlugins(listOf(plugin {
            stale = this
            command("fail", "Fail") { error("command failed") }
            command("wait", "Wait") { call ->
                started.complete(Unit)
                call.signal.awaitAbort()
                "stopped"
            }
            command("inspect", "Inspect") { "live" }
        }))
        val failed = assertFailsWith<IllegalStateException> { runtime.invokeCommand("fail") }
        assertContains(failed.message.orEmpty(), "command failed")
        val running = async { assertFailsWith<IllegalStateException> { runtime.invokeCommand("wait") } }
        started.await()
        val attempt = assertNotNull(runtime.attempts.value)
        assertFalse(runtime.steer(attempt, "no"))
        assertFalse(runtime.followUp(attempt, "no"))
        assertFailsWith<IllegalStateException> { runtime.prompt("during") }
        assertFailsWith<IllegalStateException> { runtime.invokeCommand("inspect") }
        assertTrue(runtime.stop(attempt))
        val aborted = running.await()
        assertContains(aborted.message.orEmpty(), "aborted")
        assertNull(runtime.attempts.value)
        assertEquals("live", runtime.invokeCommand("inspect"))
        assertTrue(handle.dispose())
        assertTrue(runtime.commands.isEmpty())
        assertFailsWith<IllegalArgumentException> { runtime.invokeCommand("inspect") }
        assertFailsWith<IllegalStateException> { stale.command("inspect", "Inspect") { "late" } }
        runtime.close()
        assertFailsWith<IllegalStateException> { runtime.invokeCommand("inspect") }
    }

    @Test fun reloadDuringACommandKeepsThePinnedGenerationUntilTheCallEnds() = runTest {
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val runtime = host()
        runtime.reloadPlugins(listOf(plugin("old") {
            command("wait", "Wait old") { call ->
                started.complete(Unit)
                resume.await()
                assertFalse(call.signal.aborted)
                "old"
            }
            command("inspect", "Inspect old") { "old-inspect" }
        }))
        val running = async { runtime.invokeCommand("wait") }
        started.await()
        val next = runtime.reloadPlugins(listOf(plugin("new") {
            command("wait", "Wait new") { "new" }
            command("inspect", "Inspect new") { "new-inspect" }
        }))
        assertEquals("old", runtime.plugins.single().version)
        assertEquals("Wait old", runtime.commands.single { it.name == "wait" }.description)
        resume.complete(Unit)
        assertEquals("old", running.await())
        assertEquals("new", runtime.plugins.single().version)
        assertEquals("new-inspect", runtime.invokeCommand("inspect"))
        assertTrue(next.dispose())
        runtime.close()
    }

    @Test fun reservedToolsDoNotBecomeCommandsAndUnknownNamesStayRejected() = runTest {
        val tool = AgentTool(ToolDeclaration("inspect", "Reserved", JsonObject(emptyMap()))) { _, _, _, _ ->
            error("tool")
        }
        val runtime = host(tools = listOf(Registration(tool, Effect.READ, "base")))
        runtime.reloadPlugins(listOf(plugin {
            command("inspect", "Host inspect") { "command" }
        }))
        assertEquals("inspect", runtime.state.tools.single().name)
        assertEquals("command", runtime.invokeCommand("inspect"))
        assertFailsWith<IllegalArgumentException> { runtime.invokeCommand("missing") }
        val first = runtime.invokeCommand("inspect")
        val second = runtime.invokeCommand("inspect")
        assertEquals(first, second)
        assertNotEquals("", first)
        runtime.close()
    }
}
