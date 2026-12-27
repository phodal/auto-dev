package cc.unitmesh.autodev.host.plugins

import cc.unitmesh.autodev.agent.AgentEvent
import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.host.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.*

class BundledPluginCatalogTest {
    private val model = Model("fixture", "local", "test")
    private val audit = PluginGrant("audit", observeEvents = true)
    private val events = mutableListOf<String>()

    private fun host(
        grants: List<PluginGrant> = listOf(audit),
        session: String = "one",
        respond: suspend () -> Unit = {}
    ) = ExecutionHost(
        ExecutionBinding("owner", session, "local", "/$session"),
        SessionManager.inMemory("/$session", session), model,
        ModelStream { _, _ ->
            respond()
            Message.assistant(model, listOf(textBlock("done")))
        },
        emptyList(), Authorizer { Permission.Allow }, pluginGrants = grants
    )

    private fun observer(version: String) = HostPlugin("audit", version) {
        val tag = "${binding.sessionId}@$version"
        var turns = 0
        events += "open $tag"
        subscribe { if (it is AgentEvent.AgentEnd) events += "end $tag/${++turns}" }
        onDispose { events += "close $tag" }
    }

    @Test fun declarationsAreInertAndEachActivationHasFreshState() = runTest {
        val declared = mutableListOf(observer("1"), observer("2"))
        val catalog = BundledPluginCatalog(declared)
        declared.clear()
        val plan = catalog.sources("""["audit@1"]""")
        assertEquals(listOf("1", "2"), catalog.available.map { it.version })
        assertTrue(events.isEmpty())
        val first = host()
        val second = host(session = "two")
        val old = first.reloadSources(plan)
        second.reloadSources(plan)
        first.prompt("before")
        catalog.reload(first, """["audit@1"]""")
        assertFalse(old.dispose())
        second.prompt("independent")
        first.prompt("after")
        catalog.reload(first, "[]")
        assertTrue(first.plugins.isEmpty())
        first.close()
        second.close()
        assertEquals(listOf("open one@1", "open two@1", "end one@1/1", "open one@1", "close one@1",
            "end two@1/1", "end one@1/1", "close one@1", "close two@1"), events)
    }

    @Test fun referencesAreExactAndCannotBePathsRangesOrPolicies() {
        val plugin = HostPlugin("org.example-v2_a", "2.0.0-rc.1+build.3") {}
        val catalog = BundledPluginCatalog(listOf(plugin))
        assertEquals(plugin.id, catalog.sources("""["org.example-v2_a@2.0.0-rc.1+build.3"]""").single().id)
        assertFailsWith<IllegalArgumentException> { BundledPluginCatalog(listOf(plugin, plugin)) }
        for (value in listOf(" x", "x ", "x@y", "x..y", "./x", "/abs", "a\\b", "file:x", "x*", "x\n")) {
            assertFailsWith<IllegalArgumentException> { BundledPluginCatalog(listOf(HostPlugin(value, "1") {})) }
            assertFailsWith<IllegalArgumentException> { BundledPluginCatalog(listOf(HostPlugin("x", value) {})) }
        }
    }

    @Test fun theEntireSelectionAndHostGrantsAreCheckedBeforeAnyFactoryRuns() = runTest {
        val catalog = BundledPluginCatalog(listOf(observer("1"), observer("2"), HostPlugin("other", "1") {
            fail("An ungranted factory ran")
        }))
        val runtime = host()
        for (bad in listOf(
            "", "[", "null", "{}", "\"audit@1\"", """[null]""", """[1]""",
            """["audit@1",{"id":"other","version":"1","observeEvents":true}]""",
            """["audit@1",{"path":"plugin.jar"}]""", """["audit@1","https://invalid.test/plugin"]""",
            """["audit@1","../plugin.jar@1"]""", """["audit@1","${"a.".repeat(4096)}b@1"]""",
            """["audit@1","audit@1"]""", """["audit@1","audit@2"]""", """["audit@1","other@1"]""",
            """["audit@1","unknown@1"]""", """["audit@1","audit@3"]""", """["audit@1","audit@*"]""",
            """["audit@1","Audit@1"]""", """["audit@1","audit@1 "]""", """["audit@1","audit@1@2"]"""
        )) {
            assertFailsWith<IllegalArgumentException>(bad) { catalog.reload(runtime, bad) }
        }
        assertTrue(events.isEmpty())
        assertTrue(runtime.plugins.isEmpty())
        runtime.close()
    }

    @Test fun typedDependenciesAreValidatedBeforeInstallAndDisposedInReverseOrder() = runTest {
        val runtime = host(listOf(audit, PluginGrant("index")))
        val data = ServiceKey<String>("data")
        val view = ServiceKey<String>("view")
        val catalog = BundledPluginCatalog(listOf(
            HostPlugin("audit", "1", requires = setOf(data), provides = setOf(view)) {
                events += service(data)
                provide(view, "ready")
                onDispose { events += "close audit" }
            },
            HostPlugin("index", "1", provides = setOf(data)) {
                events += "open index"
                provide(data, binding.workspace)
                onDispose { events += "close index" }
            },
            HostPlugin("index", "2", requires = setOf(view), provides = setOf(data)) { fail("cycle") },
            HostPlugin("index", "3", provides = setOf(ServiceKey<String>("data"))) { fail("wrong key") }
        ))
        for (bad in listOf("""["audit@1"]""", """["audit@1","index@2"]""", """["audit@1","index@3"]""")) {
            assertFailsWith<IllegalArgumentException> { catalog.reload(runtime, bad) }
        }
        assertTrue(events.isEmpty())
        catalog.reload(runtime, """["audit@1","index@1"]""")
        catalog.reload(runtime, """["index@1"]""")
        assertEquals(listOf("index"), runtime.plugins.map { it.id })
        runtime.close()
        assertEquals(listOf("open index", "/one", "open index", "close audit", "close index", "close index"), events)
    }

    @Test fun failedInstallAndPrivilegeEscalationLeaveTheOldGraphLive() = runTest {
        val runtime = host()
        lateinit var stale: PluginScope
        val catalog = BundledPluginCatalog(listOf(observer("1"), HostPlugin("audit", "2") {
            stale = this
            subscribe { events += "leaked" }
            onDispose { events += "rollback" }
            error("broken")
        }, HostPlugin("audit", "3") {
            onDispose { events += "denied" }
            val declaration = ToolDeclaration("exec", "test", JsonObject(emptyMap()))
            tool(AgentTool(declaration) { _, _, _, _ -> fail() }, Effect.PROCESS)
        }))
        val active = catalog.reload(runtime, """["audit@1"]""")
        assertFailsWith<IllegalStateException> { catalog.reload(runtime, """["audit@2"]""") }
        assertFailsWith<IllegalStateException> { stale.subscribe {} }
        assertFailsWith<IllegalArgumentException> { catalog.reload(runtime, """["audit@3"]""") }
        assertFailsWith<IllegalArgumentException> { catalog.reload(runtime, """["audit@99"]""") }
        assertEquals(listOf(PluginDescriptor("audit", "1", PluginFormat.BUNDLED)), runtime.plugins)
        runtime.prompt("old")
        assertTrue(active.dispose())
        runtime.close()
        assertEquals(listOf("open one@1", "rollback", "denied", "end one@1/1", "close one@1"), events)
    }

    @Test fun replacementActivatesOnlyAfterTheCurrentAttemptSettles() = runTest {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val runtime = host {
            entered.complete(Unit)
            finish.await()
        }
        val catalog = BundledPluginCatalog(listOf(observer("1"), observer("2")))
        val old = catalog.reload(runtime, """["audit@1"]""")
        val first = async { runtime.prompt("first") }
        entered.await()
        val next = catalog.reload(runtime, """["audit@2"]""")
        assertFailsWith<IllegalArgumentException> { catalog.reload(runtime, """["audit@3"]""") }
        assertEquals("1", runtime.plugins.single().version)
        assertFalse(old.dispose())
        finish.complete(Unit)
        first.await()
        assertEquals("2", runtime.plugins.single().version)
        runtime.prompt("second")
        assertTrue(next.dispose())
        runtime.close()
        assertEquals(listOf(
            "open one@1", "open one@2", "end one@1/1", "close one@1", "end one@2/1", "close one@2"
        ), events)
    }
}
