package cc.unitmesh.autodev.host.plugins

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.host.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class HostPluginTest {
    private val model = Model("fixture", "local", "test")
    private val owner = ExecutionBinding("owner", "session", "laptop", "/one")
    private val schema = Json.parseToJsonElement(
        """{"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}"""
    ).jsonObject
    private val graph = ServiceKey<Map<String, List<String>>>("code-graph")
    private val reviewer = PluginGrant("review", mapOf("references" to Effect.READ), observeEvents = true)
    private val grants = listOf(PluginGrant("index"), reviewer)
    private fun query(name: String = "references") =
        ToolCall("call", name, buildJsonObject { put("name", "parse") })
    private fun use(name: String = "references") =
        Message.assistant(model, listOf(query(name).fields), StopReason.TOOL_USE)
    private fun answer(text: String) = Message.assistant(model, listOf(textBlock(text)))

    private fun host(
        binding: ExecutionBinding = owner,
        policy: List<PluginGrant> = grants,
        base: List<Registration> = emptyList(),
        authorize: Authorizer = Authorizer { Permission.Allow },
        hooks: ToolHooks = ToolHooks(),
        respond: suspend (ModelRequest) -> Message = {
            val last = it.messages.last()
            if (last.role == "toolResult") answer(last.text) else use()
        }
    ) = ExecutionHost(
        binding, SessionManager.inMemory(binding.workspace, binding.sessionId), model,
        ModelStream { request, _ -> respond(request) }, base, authorize, hooks = hooks, pluginGrants = policy
    )

    // A tiny review plugin inspects a workspace-local index without loading language or IDE infrastructure.
    private fun review(version: String, events: MutableList<String>) = listOf(
        HostPlugin("review", version, requires = setOf(graph)) {
            val index = service(graph)
            tool(AgentTool(ToolDeclaration("references", "Find references $version", schema)) { _, args, _, _ ->
                ToolResult.text(index[args.string("name")].orEmpty().joinToString())
            }, Effect.READ)
            subscribe { if (it is AgentEvent.AgentEnd) events.add("end:$version") }
            onDispose { events.add("review:$version") }
        },
        HostPlugin("index", version, provides = setOf(graph)) {
            provide(graph, mapOf("parse" to listOf("${binding.workspace}/$version.kt")))
            onDispose { events.add("index:$version") }
        }
    )

    @Test fun independentBindingsAndReleaseInReverseDependencyOrder() = runTest {
        val events = mutableListOf<String>()
        val a = host()
        val b = host(owner.copy(workspace = "/two", sessionId = "other"))
        val plan = review("v1", events)
        val handle = a.reloadPlugins(plan)
        b.reloadPlugins(plan)
        val left = async { a.prompt("check").messages.last().text }
        val right = async { b.prompt("check").messages.last().text }
        assertEquals("/one/v1.kt", left.await())
        assertEquals("/two/v1.kt", right.await())
        assertTrue(handle.dispose())
        assertFalse(handle.dispose())
        assertTrue(a.state.tools.isEmpty())
        assertContains(a.prompt("again").messages.last().text, "not found")
        assertEquals(listOf("end:v1", "end:v1", "review:v1", "index:v1"), events)
        assertEquals("/two/v1.kt", b.prompt("again").messages.last().text)
        b.close()
        b.close()
        assertEquals(listOf("end:v1", "review:v1", "index:v1"), events.takeLast(3))
        assertFailsWith<IllegalStateException> { b.reloadPlugins(plan) }
        a.close()
    }

    @Test fun dependencyChecksRunBeforeActivationAndRejectForgedKeys() = runTest {
        val runtime = host()
        var installs = 0
        val code = ServiceKey<String>("code")
        val index = HostPlugin("index", "v", requires = setOf(code), provides = setOf(graph)) { installs++ }
        val review = HostPlugin("review", "v", requires = setOf(graph), provides = setOf(code)) { installs++ }
        val other = HostPlugin("index", "v", provides = setOf(ServiceKey<String>(graph.name))) { installs++ }
        suspend fun reject(vararg plugins: HostPlugin) {
            assertFailsWith<IllegalArgumentException> { runtime.reloadPlugins(plugins.toList()) }
        }
        reject(index)
        reject(index, review)
        reject(review, other)
        reject(review, review)
        reject(review, HostPlugin("index", "v", provides = setOf(code)) { installs++ })
        reject(HostPlugin("untrusted", "v") { installs++ })
        assertEquals(0, installs)
        reject(HostPlugin("index", "v", provides = setOf(graph)) {})
        reject(HostPlugin("review", "v") { service(graph) })
        reject(HostPlugin("review", "v") { provide(graph, emptyMap()) })
        runtime.close()
    }

    @Test fun failedActivationRollsBackEvenAfterRegisteringToolsAndListeners() = runTest {
        val runtime = host()
        val events = mutableListOf<String>()
        val original = runtime.reloadPlugins(review("v1", events))
        val bad = HostPlugin("review", "v2", requires = setOf(graph)) {
            onDispose { events.add("rollback") }
            subscribe { events.add("leak") }
            tool(AgentTool(ToolDeclaration("references", "Invalid", schema)) { _, _, _, _ -> fail() }, Effect.READ)
            error("broken setup")
        }
        assertFailsWith<IllegalStateException> { runtime.reloadPlugins(listOf(review("v2", events).last(), bad)) }
        assertEquals(listOf("rollback", "index:v2"), events)
        assertEquals("/one/v1.kt", runtime.prompt("still works").messages.last().text)
        assertEquals("end:v1", events.last())
        assertTrue(original.dispose())
        runtime.close()
    }

    @Test fun cancelledReloadCannotPublishAndCleanupFailuresDoNotLeakOtherResources() = runTest {
        val runtime = host()
        val events = mutableListOf<String>()
        runtime.reloadPlugins(review("old", events))
        val cancelled = launch {
            val task = coroutineContext.job
            runtime.reloadPlugins(listOf(HostPlugin("review", "new") {
                onDispose { events.add("cancelled") }
                onDispose { error("cleanup failed") }
                task.cancel()
            }))
        }
        cancelled.join()
        assertTrue(cancelled.isCancelled)
        assertEquals(listOf("cancelled"), events)
        assertContains(assertNotNull(runtime.lastPluginError.value), "cleanup failed")
        assertEquals("/one/old.kt", runtime.prompt("still active").messages.last().text)
        runtime.close()
    }

    @Test fun observerFailureIsReportedAndAFailedRunStillReleasesAPendingUnload() = runTest {
        val events = mutableListOf<String>()
        val runtime = host { answer("done") }
        val handle = runtime.reloadPlugins(listOf(HostPlugin("review", "1") {
            subscribe { if (it is AgentEvent.AgentStart) error("observer unavailable") }
            onDispose { events.add("released") }
        }))
        assertEquals("done", runtime.prompt("observe").messages.last().text)
        assertContains(assertNotNull(runtime.lastPluginError.value), "observer unavailable")
        val release = runtime.subscribe { event, _ ->
            if (event is AgentEvent.AgentStart) {
                assertTrue(handle.dispose())
                assertTrue(events.isEmpty())
                error("host listener failed")
            }
        }
        assertFailsWith<IllegalStateException> { runtime.prompt("fail") }
        release()
        assertEquals(listOf("released"), events)
        assertFalse(handle.dispose())
        runtime.close()
    }

    @Test fun reloadKeepsTheAttemptPinnedAndRetiresSupersededCandidates() = runTest {
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val declarations = mutableListOf<String?>()
        val operations = mutableListOf<Operation>()
        val runtime = host(authorize = Authorizer { operations.add(it); Permission.Allow }) { request ->
            declarations.add(Transcript.tools(request.messages)["references"]?.string("description"))
            if (request.messages.last().role == "toolResult") answer(request.messages.last().text)
            else {
                started.complete(Unit)
                resume.await()
                use()
            }
        }
        val original = runtime.reloadPlugins(review("old", events))
        val running = async { runtime.prompt("check") }
        started.await()
        val next = runtime.reloadPlugins(review("interim", events))
        val final = runtime.reloadPlugins(review("new", events))
        assertFalse(original.dispose())
        assertFalse(next.dispose())
        assertEquals(listOf("review:interim", "index:interim"), events)
        assertEquals("Find references old", runtime.state.tools.single().declaration.description)
        resume.complete(Unit)
        assertEquals("/one/old.kt", running.await().messages.last().text)
        assertEquals(listOf("end:old", "review:old", "index:old"), events.takeLast(3))
        assertEquals("/one/new.kt", runtime.prompt("again").messages.last().text)
        assertEquals(listOf("review@old", "review@new"), operations.map { it.version })
        assertTrue(final.dispose())
        runtime.prompt("after unload")
        assertEquals(listOf("Find references old", "Find references old", "Find references new",
            "Find references new", null, null), declarations)
        assertEquals(listOf("end:new", "review:new", "index:new"), events.takeLast(3))
        runtime.close()
    }

    @Test fun explicitGrantsCannotBeWidenedOrShadowExistingTools() = runTest {
        val tool = AgentTool(ToolDeclaration("references", "Reserved", schema)) { _, _, _, _ -> fail() }
        val mutable = mutableMapOf(tool.name to Effect.READ)
        val runtime = host(policy = listOf(PluginGrant("review", mutable)))
        mutable[tool.name] = Effect.PROCESS
        val process = HostPlugin("review", "1") { tool(tool, Effect.PROCESS) }
        assertFailsWith<IllegalArgumentException> { runtime.reloadPlugins(listOf(process)) }
        assertFailsWith<IllegalArgumentException> {
            runtime.reloadPlugins(listOf(HostPlugin("review", "1") { subscribe {} }))
        }
        val collision = host(base = listOf(Registration(tool, Effect.READ, "base")))
        assertFailsWith<IllegalArgumentException> { collision.reloadPlugins(review("1", mutableListOf())) }
        assertEquals("Reserved", collision.state.tools.single().declaration.description)
        var captured: PluginScope? = null
        runtime.reloadPlugins(listOf(HostPlugin("review", "2") { captured = this }))
        assertFailsWith<IllegalStateException> { assertNotNull(captured).tool(tool, Effect.READ) }
        runtime.close()
        collision.close()
    }

    @Test fun finalArgumentsAndWriteReceiptsFollowTheHostEvenForPluginTools() = runTest {
        val operations = mutableListOf<Operation>()
        var writes = 0
        var allowed = false
        var calls = 0
        val runtime = host(
            policy = listOf(PluginGrant("save", mapOf("report" to Effect.WRITE))),
            authorize = Authorizer {
                operations.add(it)
                if (allowed) Permission.Allow else Permission.Deny("not approved")
            },
            hooks = ToolHooks(before = { BeforeTool(arguments = buildJsonObject { put("name", "final") }) })
        ) { if (++calls in listOf(1, 3, 4)) use("report") else answer("done") }
        runtime.reloadPlugins(listOf(HostPlugin("save", "2") {
            tool(AgentTool(ToolDeclaration("report", "Save report", schema)) { _, args, _, _ ->
                writes++
                ToolResult.text(args.string("name")!!)
            }, Effect.WRITE)
        }))
        val denied = runtime.prompt("save")
        assertEquals("not approved", denied.messages.single { it.role == "toolResult" }.text)
        assertEquals(Receipt.Missing, runtime.receipts.lookup(operations.single()))
        assertEquals(0, writes)
        allowed = true
        val success = runtime.prompt("save")
        val last = operations.last()
        assertEquals("save@2", last.version)
        assertEquals(owner, last.binding)
        assertEquals(success.attempt.id, last.key.attemptId)
        assertEquals("final", last.arguments.string("name"))
        assertEquals(2, success.messages.count { it.role == "toolResult" })
        assertEquals(1, writes)
        assertIs<Receipt.Completed>(runtime.receipts.lookup(last))
        runtime.close()
    }
}
