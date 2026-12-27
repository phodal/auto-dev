package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.coding.session.SessionManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class AgentSessionRuntimeTest {
    private class Session(private val id: String, private val events: MutableList<String>) : RuntimeSession {
        var rejectShutdown = false
        override suspend fun abortAndWait() { events.add("$id.abort") }
        override suspend fun shutdown(reason: SessionChange, target: String?) {
            events.add("$id.shutdown($reason,$target)")
            if (rejectShutdown) error("teardown failed")
        }
        override fun invalidate() { events.add("$id.invalidate") }
        override suspend fun settle() { events.add("$id.settle") }
    }

    @Test fun vetoAndFailureLeaveTheOriginalBindingUsable() = runTest {
        val events = mutableListOf<String>()
        val current = Session("one", events)
        val runtime = AgentSessionRuntime(current)
        assertFalse(runtime.replace({ null }))
        assertFailsWith<IllegalArgumentException> { runtime.replace({ throw IllegalArgumentException("bad path") }) }
        assertTrue(events.isEmpty())
        assertFailsWith<IllegalStateException> {
            runtime.replace({ SessionReplacement(SessionChange.NEW, null) { error("open failed") } })
        }
        assertSame(current, runtime.current)
        assertEquals(listOf("one.abort"), events)
        runtime.dispose()
    }

    @Test fun teardownFailureReleasesTheCandidateAndAllowsRetry() = runTest {
        val events = mutableListOf<String>()
        val current = Session("one", events)
        val runtime = AgentSessionRuntime(current) { _, _ -> events.add("retire") }
        current.rejectShutdown = true
        assertFailsWith<IllegalStateException> {
            runtime.replace({ SessionReplacement(SessionChange.NEW, null) { Session("two", events) } })
        }
        assertSame(current, runtime.current)
        assertEquals(listOf("one.abort", "one.shutdown(NEW,null)", "two.invalidate", "retire"), events)
        current.rejectShutdown = false
        assertTrue(runtime.replace({ SessionReplacement(SessionChange.NEW, null) { Session("three", events) } }))
        runtime.dispose()
    }

    @Test fun switchIsExclusiveAndExitWaitsForRebind() = runTest {
        val events = mutableListOf<String>()
        val current = Session("one", events)
        val next = Session("two", events)
        val runtime = AgentSessionRuntime(current) { previous, replacement ->
            assertSame(current, previous)
            assertSame(next, replacement)
            events.add("retire")
        }
        val started = CompletableDeferred<Unit>()
        val opening = CompletableDeferred<Unit>()
        val switching = async {
            runtime.replace({
                SessionReplacement(SessionChange.RESUME, "/session") {
                    started.complete(Unit)
                    opening.await()
                    next
                }
            }) {
                assertSame(it, runtime.current)
                events.add("rebind")
            }
        }
        started.await()
        assertSame(current, runtime.current)
        assertFailsWith<IllegalStateException> { runtime.replace({ null }) }
        val closing = async { runtime.dispose() }
        opening.complete(Unit)
        assertTrue(switching.await())
        closing.await()
        runtime.dispose()
        assertFailsWith<IllegalStateException> { runtime.replace({ null }) }
        assertEquals(listOf(
            "one.abort", "one.shutdown(RESUME,/session)", "one.invalidate", "retire", "rebind",
            "two.abort", "two.shutdown(QUIT,null)", "two.invalidate", "two.settle"
        ), events)
    }

    @Test fun forkBeforeUserPreservesTextAndParentWhileCloneAcceptsAnyEntry() {
        val manager = SessionManager.inMemory()
        val previous = manager.appendThinkingLevelChange("low")
        val id = manager.appendMessage(buildJsonObject {
            put("role", "user")
            putJsonArray("content") {
                addJsonObject { put("type", "text"); put("text", "before") }
                addJsonObject { put("type", "image"); put("data", "opaque") }
                addJsonObject { put("type", "text"); put("text", "after") }
            }
        })
        assertEquals(SessionForkTarget(previous, "beforeafter"), manager.forkTarget(id))
        assertEquals(SessionForkTarget(previous), manager.forkTarget(previous, at = true))
        assertFailsWith<IllegalArgumentException> { manager.forkTarget(previous) }
        assertEquals(listOf(id to "beforeafter"), manager.messagesForForking())
    }
}
