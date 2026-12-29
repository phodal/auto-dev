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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.test.*

class PluginSourceTest {
    private val binding = ExecutionBinding("owner", "session", "local", "/project")
    private val model = Model("fixture", "local", "test")
    private val events = mutableListOf<String>()

    private fun host(respond: suspend () -> Unit = {}) = ExecutionHost(
        binding, SessionManager.inMemory(binding.workspace, binding.sessionId), model,
        ModelStream { _, _ ->
            respond()
            Message.assistant(model, listOf(textBlock("done")))
        },
        emptyList(), Authorizer { Permission.Allow },
        pluginGrants = listOf(PluginGrant("a", observeEvents = true), PluginGrant("b"))
    )

    private fun source(id: String, open: suspend () -> LoadedPlugin) =
        PluginSource(id, PluginFormat.BUNDLED) { target ->
            assertEquals(binding, target)
            events.add("open:$id")
            open()
        }

    private fun observer(version: String) = LoadedPlugin(HostPlugin("a", version) {
        subscribe { if (it is AgentEvent.AgentEnd) events.add("end:$version") }
        onDispose { events.add("dispose:$version") }
    }) { events.add("release:$version") }

    @Test fun validatesTheWholePlanBeforeOpeningEvenTheFirstSource() = runTest {
        val runtime = host()
        fun candidate(id: String, format: PluginFormat = PluginFormat.BUNDLED) =
            PluginSource(id, format) { fail("Unexpected open: $id") }
        for (id in listOf(" ", "a@1")) {
            assertFailsWith<IllegalArgumentException> { candidate(id) }
        }
        val formats = supportedPluginFormats()
        assertContains(formats, PluginFormat.BUNDLED)
        val unsupported = PluginFormat.entries.filterNot { it in formats }
        assertTrue(unsupported.isNotEmpty())
        val invalid = listOf(candidate("ungranted"), candidate("a")) + unsupported.map { candidate("b", it) }
        for (last in invalid) {
            assertFailsWith<IllegalArgumentException> { runtime.reloadSources(listOf(candidate("a"), last)) }
        }
        runtime.close()
    }

    @Test fun unloadDisposesDependentsFirstThenReleasesInReverseOpenOrderDespiteFailure() = runTest {
        val runtime = host()
        val key = ServiceKey<String>("service")
        val consumer = source("a") {
            LoadedPlugin(HostPlugin("a", "1", requires = setOf(key)) {
                val value = service(key)
                onDispose { events.add("dispose:$value") }
            }) { events.add("release:a") }
        }
        val provider = source("b") {
            LoadedPlugin(HostPlugin("b", "1", provides = setOf(key)) {
                provide(key, "a")
                onDispose { events.add("dispose:b") }
            }) {
                events.add("release:b")
                error("release failed")
            }
        }
        val handle = runtime.reloadSources(listOf(consumer, provider))
        assertEquals(listOf("open:a", "open:b"), events)
        assertTrue(handle.dispose())
        assertContains(assertNotNull(runtime.lastPluginError.value), "release failed")
        assertFalse(handle.dispose())
        runtime.close()
        assertEquals(listOf("open:a", "open:b", "dispose:a", "dispose:b", "release:b", "release:a"), events)
    }

    @Test fun rejectsAnIdentitySwapEvenWhenBothIdsAreGranted() = runTest {
        val runtime = host()
        val impostor = source("a") {
            LoadedPlugin(HostPlugin("b", "1") { fail("Installed under the wrong grant") }) {
                events.add("release:b")
            }
        }
        assertFailsWith<IllegalArgumentException> { runtime.reloadSources(listOf(impostor)) }
        assertTrue(runtime.plugins.isEmpty())
        runtime.close()
        assertEquals(listOf("open:a", "release:b"), events)
    }

    @Test fun failuresDuringOpenGraphValidationAndInstallLeaveTheOldSourceLive() = runTest {
        val runtime = host()
        val old = runtime.reloadSources(listOf(source("a") { observer("old") }))
        val next = source("a") { observer("new") }
        val broken = source("b") { error("open failed") }
        assertFailsWith<IllegalStateException> { runtime.reloadSources(listOf(next, broken)) }
        assertEquals(listOf("open:a", "open:a", "open:b", "release:new"), events)
        events.clear()

        val missing = source("b") {
            LoadedPlugin(HostPlugin("b", "1", requires = setOf(ServiceKey<String>("missing"))) {
                fail("Installed before dependency validation")
            }) { events.add("release:b") }
        }
        assertFailsWith<IllegalArgumentException> { runtime.reloadSources(listOf(next, missing)) }
        assertEquals(listOf("open:a", "open:b", "release:b", "release:new"), events)
        events.clear()

        val partial = source("b") {
            LoadedPlugin(HostPlugin("b", "1") {
                onDispose { events.add("dispose:b") }
                error("install failed")
            }) { events.add("release:b") }
        }
        assertFailsWith<IllegalStateException> { runtime.reloadSources(listOf(next, partial)) }
        runtime.prompt("still active")
        assertTrue(old.dispose())
        runtime.close()
        assertEquals(listOf(
            "open:a", "open:b", "dispose:b", "dispose:new", "release:b", "release:new",
            "end:old", "dispose:old", "release:old"
        ), events)
    }

    @Test fun reopeningTheSameSourcePinsItsOldInstanceUntilTheLastEvent() = runTest {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val runtime = host {
            started.complete(Unit)
            finish.await()
        }
        var generation = 0
        val reusable = source("a") {
            yield()
            observer((++generation).toString())
        }
        val old = runtime.reloadSources(listOf(reusable))
        val request = async { runtime.prompt("first") }
        started.await()
        val interim = runtime.reloadSources(listOf(reusable))
        val current = runtime.reloadSources(listOf(reusable))
        assertFalse(old.dispose())
        assertFalse(interim.dispose())
        assertEquals("1", runtime.plugins.single().version)
        assertEquals(listOf("open:a", "open:a", "open:a", "dispose:2", "release:2"), events)
        events.clear()
        finish.complete(Unit)
        request.await()
        assertEquals(listOf("end:1", "dispose:1", "release:1"), events)
        assertEquals(listOf(PluginDescriptor("a", "3", PluginFormat.BUNDLED)), runtime.plugins)
        runtime.prompt("second")
        runtime.close()
        runtime.close()
        assertFalse(current.dispose())
        assertEquals(listOf("end:1", "dispose:1", "release:1", "end:3", "dispose:3", "release:3"), events)
    }

    @Test fun cancellingASuspendedOpenReleasesOnlyCompletedOpensAndAllowsRetry() = runTest {
        val runtime = host()
        val started = CompletableDeferred<Unit>()
        val waiting = source("b") {
            started.complete(Unit)
            awaitCancellation()
        }
        val reload = launch { runtime.reloadSources(listOf(source("a") { observer("first") }, waiting)) }
        started.await()
        reload.cancelAndJoin()
        assertTrue(runtime.plugins.isEmpty())
        val bundled = PluginSource.bundled(HostPlugin("a", "retry") { onDispose { events.add("retry") } })
        val retry = runtime.reloadSources(listOf(bundled))
        assertEquals(listOf(PluginDescriptor("a", "retry", PluginFormat.BUNDLED)), runtime.plugins)
        assertTrue(retry.dispose())
        runtime.close()
        assertEquals(listOf("open:a", "open:b", "release:first", "retry"), events)
    }

    @Test fun cancellationAlsoReleasesAnInstanceReturnedAfterCancellation() = runTest {
        val runtime = host()
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val late = source("a") {
            withContext(NonCancellable) {
                started.complete(Unit)
                finish.await()
            }
            LoadedPlugin(HostPlugin("a", "late") { fail("Installed after cancellation") }) {
                events.add("release:late")
            }
        }
        val reload = launch { runtime.reloadSources(listOf(late)) }
        started.await()
        reload.cancel()
        finish.complete(Unit)
        reload.join()
        assertTrue(reload.isCancelled)
        assertTrue(runtime.plugins.isEmpty())
        runtime.close()
        assertEquals(listOf("open:a", "release:late"), events)
    }

    @Test fun closingWhileOpenIsSuspendedRetiresTheOldAndLateSourcesExactlyOnce() = runTest {
        val runtime = host()
        val old = runtime.reloadSources(listOf(source("a") { observer("old") }))
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var installed = false
        val late = source("a") {
            started.complete(Unit)
            finish.await()
            LoadedPlugin(HostPlugin("a", "late") {
                installed = true
                onDispose { events.add("dispose:late") }
            }) { events.add("release:late") }
        }
        val reload = async {
            assertFailsWith<IllegalStateException> { runtime.reloadSources(listOf(late)) }
        }
        started.await()
        runtime.prompt("during open")
        runtime.close()
        assertFalse(old.dispose())
        assertEquals(listOf("open:a", "open:a", "end:old", "dispose:old", "release:old"), events)
        events.clear()
        finish.complete(Unit)
        reload.await()
        assertTrue(runtime.plugins.isEmpty())
        assertFailsWith<IllegalStateException> { runtime.reloadSources(listOf(late)) }
        runtime.close()
        // A closed host may reject before install or dispose the staged candidate before publication.
        val expected = if (installed) listOf("dispose:late", "release:late") else listOf("release:late")
        assertEquals(expected, events)
    }
}
