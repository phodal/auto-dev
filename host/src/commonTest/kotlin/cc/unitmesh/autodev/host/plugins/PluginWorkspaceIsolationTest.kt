package cc.unitmesh.autodev.host.plugins

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.host.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class PluginWorkspaceIsolationTest {
    private val model = Model("fixture", "local", "test")
    private val source = ServiceKey<String>("source")
    private val schema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
    }

    // Deliberately reuse the principal, session id, service token, tool name and provider call id.
    private inner class Workspace(path: String, effect: Effect) {
        val binding = ExecutionBinding("owner", "session", "local", path)
        val waiting = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val operations = mutableListOf<Operation>()
        val host = ExecutionHost(
            binding, SessionManager.inMemory(path, binding.sessionId), model,
            ModelStream { request, _ ->
                val last = request.messages.last()
                if (last.role == "toolResult") Message.assistant(model, listOf(textBlock(last.text)))
                else Message.assistant(model, listOf(ToolCall("same", "snapshot", buildJsonObject {}).fields), StopReason.TOOL_USE)
            },
            emptyList(), Authorizer { operation ->
                operations.add(operation)
                waiting.complete(Unit)
                resume.await()
                Permission.Allow
            },
            pluginGrants = listOf(
                PluginGrant("index"), PluginGrant("review", mapOf("snapshot" to effect), observeEvents = true)
            )
        )

        suspend fun run() = host.prompt("snapshot").messages.last().text
    }

    @Test fun simultaneousReloadKeepsEachWorkspaceToolsGrantsAndListenersUntilItsAttemptEnds() = runTest {
        val released = mutableListOf<String>()
        val ended = mutableListOf<String>()
        val writes = mutableListOf<String>()
        fun plugins(version: String, effect: Effect) = listOf(
            HostPlugin("index", version, provides = setOf(source)) {
                val label = "${binding.workspace}/$version"
                provide(source, label)
                onDispose { released.add(label) }
            },
            HostPlugin("review", version, requires = setOf(source)) {
                val label = service(source)
                subscribe { if (it is AgentEvent.AgentEnd) ended.add(label) }
                tool(AgentTool(ToolDeclaration("snapshot", label, schema)) { _, _, _, _ ->
                    if (effect == Effect.WRITE) writes.add(label)
                    ToolResult.text(label)
                }, effect)
            }
        )

        val a = Workspace("/a", Effect.WRITE)
        val b = Workspace("/b", Effect.READ)
        val oldA = a.host.reloadPlugins(plugins("v1", Effect.WRITE))
        val oldB = b.host.reloadPlugins(plugins("v1", Effect.READ))
        val left = async { a.run() }
        val right = async { b.run() }
        a.waiting.await()
        b.waiting.await()
        val replacement = plugins("v2", Effect.WRITE)
        val newA = a.host.reloadPlugins(replacement)
        assertFailsWith<IllegalArgumentException> { b.host.reloadPlugins(replacement) }
        assertEquals(listOf("/b/v2"), released)
        assertEquals("/a/v1", a.host.state.tools.single().declaration.description)
        assertEquals("/b/v1", b.host.state.tools.single().declaration.description)
        assertTrue(writes.isEmpty())

        b.resume.complete(Unit)
        assertEquals("/b/v1", right.await())
        assertEquals("/b/v1", b.run())
        assertTrue(oldB.dispose())
        assertTrue(b.host.state.tools.isEmpty())
        assertContains(b.run(), "not found")
        assertEquals(listOf("/b/v1", "/b/v1"), ended)
        assertEquals(listOf("/b/v2", "/b/v1"), released)
        assertEquals(2, b.operations.size)
        for (op in b.operations) {
            assertEquals(b.binding, op.binding)
            assertEquals("review@v1", op.version)
            assertEquals(Effect.READ, op.effect)
            assertEquals(Receipt.Missing, b.host.receipts.lookup(op))
        }

        a.resume.complete(Unit)
        assertEquals("/a/v1", left.await())
        assertFalse(oldA.dispose())
        assertEquals("/a/v2", a.run())
        assertEquals(listOf("/a/v1", "/a/v2"), writes)
        assertEquals(listOf("review@v1", "review@v2"), a.operations.map { it.version })
        for (op in a.operations) {
            assertEquals(a.binding, op.binding)
            assertEquals(Effect.WRITE, op.effect)
            assertIs<Receipt.Completed>(a.host.receipts.lookup(op))
            assertEquals(Receipt.Missing, b.host.receipts.lookup(op))
        }
        assertTrue(newA.dispose())
        a.host.close()
        b.host.close()
        assertEquals(listOf("/b/v1", "/b/v1", "/a/v1", "/a/v2"), ended)
        assertEquals(listOf("/b/v2", "/b/v1", "/a/v1", "/a/v2"), released)
    }
}
