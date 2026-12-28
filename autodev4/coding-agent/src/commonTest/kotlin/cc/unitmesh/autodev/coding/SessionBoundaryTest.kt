package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.LoopConfig
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.session.SessionManager
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class SessionBoundaryTest {
    private val manager = SessionManager.inMemory()
    private val model = Model("local", "test", "faux")
    private val reply = Message.assistant(model, listOf(textBlock("finished")))
    private val calls = mutableListOf<ModelRequest>()
    private val loop = LoopConfig(model, ModelStream { request, _ ->
        assertTrue(calls.size < 4)
        calls.add(request)
        reply
    })

    private fun marker(value: String) = buildJsonObject {
        put("type", "custom_message")
        put("customType", "instruction")
        put("content", value)
        put("display", false)
    }

    @Test fun previewDoesNotCommitAndSubscriptionsSeeTheEntireBatchBeforeContinuing() = runTest {
        val ids = mutableListOf<String>()
        val updates = mutableListOf<JsonObject>()
        lateinit var session: AgentSession
        session = AgentSession(manager, loop, hooks = SessionHooks(
            handles = { it == BoundaryPhase.TURN_END },
            onEntry = {
                updates.add(it)
                assertEquals("continue here", session.state.messages.last().text)
                assertEquals(4, manager.entryCount)
            }
        ) { event, preview ->
            ids.add(requireNotNull(event.messageEntryId))
            if (event.turnIndex > 0) return@SessionHooks BoundaryDecision()
            val drafts = listOf(buildJsonObject {
                put("type", "compaction")
                put("summary", "handoff")
                put("firstKeptEntryId", JsonNull)
            }, marker("continue here"))
            assertFalse(preview(emptyList()).canContinue)
            val staged = preview(drafts)
            assertTrue(staged.canContinue)
            assertContains(staged.llmMessages.first().text, "handoff")
            assertEquals(2, manager.entryCount)
            BoundaryDecision(drafts, true)
        })
        session.prompt("private turn")
        assertEquals(2, ids.distinct().size)
        assertEquals(2, updates.size)
        assertEquals(2, calls.size)
        assertTrue(calls.last().messages.none { it.text == "private turn" })
        assertEquals("continue here", calls.last().messages.last().text)
    }

    @Test fun invalidEditsDoNotPersistEarlierDraftsOrSuppressTheAnswer() = runTest {
        val failures = mutableListOf<String>()
        val session = AgentSession(manager, loop, hooks = SessionHooks(
            handles = { it == BoundaryPhase.TURN_END }, onError = { _, reason -> failures.add(reason) }
        ) { _, _ ->
            BoundaryDecision(listOf(marker("must not persist"), buildJsonObject {
                put("type", "context_edit")
                put("targetId", "other")
                put("replacement", JsonNull)
            }), true)
        })
        session.prompt("question")
        assertEquals(1, calls.size)
        assertContains(failures.single(), "other")
        assertEquals(listOf("question", "finished"), session.state.messages.map { it.text })
        assertEquals(2, manager.entryCount)
    }

    @Test fun batchJournalCommitPublishesDraftsOnlyAfterTheHostWriteSucceeds() {
        val persisted = mutableListOf<JsonObject>()
        val journaled = SessionManager.inMemory()
        journaled.attachJournal(select = {}, write = { error("drafts must use the batch commit") }) { entries, leaf ->
            persisted += entries
            assertEquals(entries.last()["id"], JsonPrimitive(leaf))
        }
        val committed = journaled.applyDrafts(listOf(marker("one"), marker("two")))
        assertEquals(2, committed.size)
        assertEquals(committed, persisted)
        assertEquals(2, journaled.entryCount)
        val failing = SessionManager.inMemory()
        failing.attachJournal(select = {}, write = { error("drafts must use the batch commit") }) { _, _ ->
            error("disk failed")
        }
        assertFails { failing.applyDrafts(listOf(marker("lost"))) }
        assertEquals(0, failing.entryCount)
        assertEquals(0, failing.getEntries().size)
        val sequential = SessionManager.inMemory()
        sequential.appendMessage(cc.unitmesh.autodev.ai.Message.user("question").fields)
        assertFails {
            sequential.applyDrafts(listOf(marker("partial"), buildJsonObject {
                put("type", "context_edit")
                put("targetId", "missing")
                put("replacement", JsonNull)
            }))
        }
        assertEquals(1, sequential.entryCount)
    }

    @Test fun abortKeepsSubmittedDraftsButSuppressesTheNextProviderCall() = runTest {
        val entered = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val session = AgentSession(manager, loop, hooks = SessionHooks(
            handles = { it == BoundaryPhase.BEFORE_SETTLE }
        ) { _, _ ->
            entered.complete(Unit)
            released.await()
            BoundaryDecision(listOf(marker("accepted")), true)
        })
        val run = async { session.prompt("question") }
        entered.await()
        assertTrue(session.isBeforeSettle)
        session.abort()
        released.complete(Unit)
        run.await()
        assertEquals(1, calls.size)
        assertFalse(session.isBusy)
        assertEquals("accepted", session.state.messages.last().text)
    }
}
