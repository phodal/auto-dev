package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.LoopConfig
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.compaction.Summarizer
import cc.unitmesh.autodev.coding.session.SessionManager
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class TreeNavigationTest {
    private val model = Model("local", "test", "faux")
    private val manager = SessionManager.inMemory()
    private val config = LoopConfig(model, ModelStream { _, _ -> fail("No model request expected") })
    private fun user(text: String) = manager.appendMessage(Message.user(text).fields)
    private fun reply(text: String) = Message.assistant(model, listOf(textBlock(text)))
    private fun assistant(text: String) = manager.appendMessage(reply(text).fields)

    @Test fun selectingAUserReturnsInputAndSummarizesOnlyTheAbandonedPath() = runTest {
        user("kept")
        val selected = assistant("kept answer")
        val target = user("restart here")
        val last = assistant("old answer")
        val session = AgentSession(manager, config)
        session.followUp(Message.user("from old branch"))
        val result = session.navigateTree(target, NavigationOptions(summarize = true, label = "checkpoint"),
            Summarizer { prompt, _ ->
                assertContains(prompt, "restart here")
                assertContains(prompt, "old answer")
                assertFalse("kept answer" in prompt)
                reply("the summary")
            }) {
            assertEquals(selected, it.commonAncestorId)
            assertEquals(listOf(target, last), it.entriesToSummarize.map { entry -> entry.string("id") })
            TreeDecision()
        }
        assertEquals("restart here", result.editorText)
        val summary = assertNotNull(result.summaryEntry)
        assertEquals(selected, summary.string("parentId"))
        assertEquals(last, summary.string("fromId"))
        assertEquals("checkpoint", manager.getLabel(summary.string("id")!!))
        assertContains(summary.string("summary")!!, "the summary")
        assertEquals(listOf("user", "assistant", "branchSummary"), session.state.messages.map { it.role })
        assertFalse(session.hasQueuedMessages())
        assertEquals(2, manager.getChildren(selected).size)
        val reopened = SessionManager.inMemory(entries = listOf(manager.header) + manager.getEntries())
        assertEquals(manager.buildSessionContext(), reopened.buildSessionContext())
    }

    @Test fun siblingsDoNotSummarizeTheDestinationOrTheCommonAncestor() = runTest {
        val first = user("common")
        val destination = assistant("right")
        manager.branch(first)
        val left = assistant("left")
        val session = AgentSession(manager, config)
        val result = session.navigateTree(destination, NavigationOptions(summarize = true)) {
            assertEquals(listOf(left), it.entriesToSummarize.map { entry -> entry.string("id") })
            TreeDecision(summary = NavigationSummary("from hook"))
        }
        assertEquals(JsonPrimitive(true), result.summaryEntry?.get("fromHook"))
        assertEquals("right", session.getLastAssistantText())
        assertEquals("branchSummary", session.state.messages.last().role)
    }

    @Test fun cancellationFailureAndVetoKeepThePreviousBranchAndPendingMessages() = runTest {
        val target = user("edit")
        val old = assistant("last")
        val before = manager.getEntries()
        val session = AgentSession(manager, config)
        val options = NavigationOptions(summarize = true)
        session.steer(Message.user("pending"))
        val started = CompletableDeferred<Unit>()
        val task = async {
            session.navigateTree(target, options, Summarizer { _, _ ->
                started.complete(Unit)
                awaitCancellation()
            })
        }
        started.await()
        assertFailsWith<IllegalStateException> { session.prompt("overtake") }
        session.abort()
        assertEquals(NavigationResult(cancelled = true, aborted = true), task.await())
        assertFailsWith<IllegalStateException> {
            session.navigateTree(target, options, Summarizer { _, _ -> error("provider failed") })
        }
        assertTrue(session.navigateTree(target) { TreeDecision(cancel = true) }.cancelled)
        assertEquals(NavigationResult(), session.navigateTree(old, options))
        assertEquals(old, manager.leafId)
        assertEquals(before, manager.getEntries())
        assertEquals("pending", session.peekQueuedMessages().single().text)
        assertEquals("last", session.getLastAssistantText())
    }

    @Test fun selectedRootInputAndCustomMessagesAreReturnedWithoutReplay() = runTest {
        val root = user("begin")
        val target = manager.appendCustomMessageEntry("note", JsonArray(listOf(textBlock("a"), textBlock("b"))), true)
        val session = AgentSession(manager, config)
        assertEquals("ab", session.navigateTree(target).editorText)
        assertEquals(root, manager.leafId)
        assertEquals("begin", session.navigateTree(root).editorText)
        assertNull(manager.leafId)
        assertTrue(session.state.messages.isEmpty())
        assertEquals(2, manager.entryCount)
    }
}
