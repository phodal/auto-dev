package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.LoopConfig
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.compaction.*
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.coding.session.timeMillis
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class SessionCompactionTest {
    private val history = SessionManager.inMemory()
    private val model = Model("local", "test", "faux")
    private val config = LoopConfig(model, ModelStream { _, _ -> fail("Unexpected provider request") })
    private val policy = CompactionPolicy(Summarizer { _, _ -> fail("Extension should supply summary") },
        CompactionSettings(keepRecentTokens = 1))

    private fun seed() {
        repeat(2) {
            history.appendMessage(Message.user("question $it").fields)
            history.appendMessage(Message.assistant(model, listOf(textBlock("answer $it"))).fields)
        }
    }

    @Test fun liveResponseCanShareTheCheckpointMillisecondButReplaysStayStale() = runTest {
        seed()
        history.appendCompaction("prior", null, 100)
        val boundary = checkNotNull(history.leafEntry).timeMillis()
        val recovery = AgentSession(history, config, compaction = policy).recovery
        val failure = Message.assistant(model, emptyList(), StopReason.ERROR, error = "prompt is too long")
        suspend fun shouldRetry(time: Long, live: Boolean): Boolean {
            val message = Message(JsonObject(failure.fields + ("timestamp" to JsonPrimitive(time))))
            val id = history.appendMessage(message.fields)
            return recovery.check(message, listOf(message), sourceId = id, live = live) { _, retry -> retry }
        }
        assertFalse(shouldRetry(boundary - 1, true))
        assertFalse(shouldRetry(boundary, false))
        assertTrue(shouldRetry(boundary, true))
    }

    @Test fun extensionCanCompactWithoutAcquiringProviderCredentials() = runTest {
        seed()
        val details = buildJsonObject { put("marker", "local") }
        val usage = buildJsonObject { put("input", 20); put("output", 7) }
        val session = AgentSession(history, config, compaction = policy.copy(beforeCompact = { prep, reason, signal, focus, _ ->
            assertEquals(CompactionReason.MANUAL, reason)
            assertEquals("key files", focus)
            assertFalse(signal.aborted)
            CompactionDecision.Replace("summary", prep.firstKeptEntryId, prep.tokensBefore, usage, details)
        }))
        val result = assertNotNull(session.compact("key files"))
        assertTrue(result.fromExtension)
        assertEquals(session.state.messages.sumOf { estimateTokens(it.fields) }, result.estimatedTokensAfter)
        assertEquals("compactionSummary", session.state.messages.first().role)
        val entry = assertNotNull(history.leafEntry)
        assertEquals(details, entry["details"])
        assertEquals(JsonPrimitive(true), entry["fromHook"])
        assertEquals(usage, entry["usage"])
        val reopened = SessionManager.inMemory(entries = listOf(history.header) + history.getEntries())
        assertEquals(history.buildSessionContext(), reopened.buildSessionContext())
    }

    @Test fun foreignCutPointAndExtensionVetoCannotMoveTheLeaf() = runTest {
        val sibling = history.appendMessage(Message.user("other branch").fields)
        history.resetLeaf()
        seed()
        val previous = history.getEntries()
        val session = AgentSession(history, config, compaction = policy.copy(beforeCompact = { _, _, _, _, _ ->
            CompactionDecision.Replace("summary", sibling, 19)
        }))
        assertFailsWith<IllegalArgumentException> { session.compact() }
        session.setCompactionPolicy(policy.copy(beforeCompact = { _, _, _, _, _ -> CompactionDecision.Cancel }))
        assertFailsWith<CancellationException> { session.compact() }
        assertFalse(session.isBusy)
        assertEquals(previous, history.getEntries())
        assertEquals(previous.last(), history.leafEntry)
    }

    @Test fun cancellingAHookCannotCommitItsReturnedSummary() = runTest {
        seed()
        val started = CompletableDeferred<Unit>()
        val session = AgentSession(history, config, compaction = policy.copy(beforeCompact = { prep, _, signal, _, _ ->
            started.complete(Unit)
            signal.awaitAbort()
            CompactionDecision.Replace("late summary", prep.firstKeptEntryId, prep.tokensBefore)
        }))
        val task = async { session.compact() }
        started.await()
        assertFailsWith<IllegalStateException> { session.refreshContext() }
        session.abort()
        assertFailsWith<CancellationException> { task.await() }
        session.waitForIdle()
        assertEquals(4, history.entryCount)
        assertEquals("answer 1", session.getLastAssistantText())
    }

    @Test fun abortedAutoCompactionReturnsWithoutThrowing() = runTest {
        seed()
        val entered = CompletableDeferred<Unit>()
        val session = AgentSession(history, config, compaction = policy.copy(
            summarizer = Summarizer { _, _ ->
                entered.complete(Unit)
                awaitCancellation()
            },
            beforeCompact = { _, _, _, _, _ -> CompactionDecision.Default }
        ))
        val signal = AbortSignal()
        val events = mutableListOf<CompactionEvent>()
        session.subscribeCompaction { events.add(it) }
        val task = async { session.recovery.compact(CompactionReason.THRESHOLD, false, signal) }
        entered.await()
        signal.abort()
        assertNull(task.await())
        assertEquals(true, events.filterIsInstance<CompactionEvent.End>().last().aborted)
        assertEquals(4, history.entryCount)
    }
}
