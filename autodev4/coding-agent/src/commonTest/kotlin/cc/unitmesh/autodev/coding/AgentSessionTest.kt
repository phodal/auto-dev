package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.compaction.*
import cc.unitmesh.autodev.coding.session.SessionManager
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class AgentSessionTest {
    private val model = Model("local", "test", "faux")
    private val history = SessionManager.inMemory()
    private val empty = JsonObject(emptyMap())
    private fun reply(text: String) = Message.assistant(model, listOf(textBlock(text)))
    private fun failure(text: String) = Message.assistant(model, emptyList(), StopReason.ERROR, error = text)
    private fun use(name: String) =
        Message.assistant(model, listOf(ToolCall("tc", name, empty).fields), StopReason.TOOL_USE)
    private fun tool(name: String, block: suspend (ToolUpdate) -> Unit = {}) =
        AgentTool(ToolDeclaration(name, name, empty)) { _, _, _, update ->
            block(update)
            ToolResult.text("saved")
        }

    @Test fun restoresBranchesAndSendsOnlyChangedSystemSections() = runTest {
        val inputs = mutableListOf<List<Message>>()
        val config = LoopConfig(model, ModelStream { request, _ ->
            inputs.add(request.messages)
            reply("answer")
        })
        fun start(vararg names: String) = AgentSession(
            history, config, names.map { tool(it) }, systemSections = { state ->
                buildJsonObject {
                    put("rules", "use approved tools")
                    put("tools", state.tools.joinToString(",") { it.name })
                    if (state.tools.any { it.name == "edit" }) put("changes", "allow edits")
                }
            }
        )
        val first = start("read", "edit")
        assertEquals(0, history.entryCount)
        first.prompt("start")
        val branch = assertNotNull(history.leafId)
        first.prompt("left")
        assertEquals(1, inputs.last().count { it.role == "system" })
        first.dispose()

        val restored = start("read")
        restored.steer(Message.user("pending"))
        restored.switchBranch(branch)
        assertFalse(restored.hasQueuedMessages())
        restored.prompt("right")
        val request = inputs.last()
        assertEquals(listOf("start", "right"), request.filter { it.role == "user" }.map { it.text })
        assertEquals(setOf("read"), Transcript.tools(request).keys)
        val diff = request.last { it.role == "system" }.fields.getValue("sections").jsonObject
        assertEquals(setOf("tools", "changes"), diff.keys)
        assertEquals(JsonNull, diff["changes"])
        assertEquals("use approved tools\n\nread", Transcript.systemPrompt(request))
        assertEquals(2, history.getChildren(branch).size)
        assertEquals(3, restored.stats().userMessages)
    }

    @Test fun sessionToolsAreDeclaredInTheFirstBranchAndSurviveReopen() = runTest {
        val requests = mutableListOf<List<Message>>()
        val config = LoopConfig(model, ModelStream { request, _ ->
            requests.add(request.messages)
            reply("done")
        })
        val read = tool("read")
        val agent = Agent(config)
        val initial = AgentSession(history, config, tools = listOf(read), systemPrompt = "instructions", existingAgent = agent)
        assertEquals(0, history.entryCount)
        initial.prompt("first")
        initial.dispose()
        val restored = AgentSession(history, config, tools = listOf(read))
        restored.prompt("second")
        restored.dispose()
        assertEquals(2, requests.size)
        for (request in requests) {
            assertEquals("instructions", Transcript.systemPrompt(request))
            assertEquals(setOf("read"), Transcript.tools(request).keys)
            assertEquals(1, request.count { it.fields.containsKey("toolsAdded") })
        }
        val persisted = history.buildSessionProjection().context.messages.map(::Message)
        assertEquals(setOf("read"), Transcript.tools(persisted).keys)
        assertEquals(1, persisted.count { it.fields.containsKey("toolsAdded") })
    }

    @Test fun failedJournalAppendNeverBecomesAToolCallOrAnInMemoryReply() = runTest {
        var called = 0
        var rejected = true
        history.attachJournal { entry ->
            if (rejected && (entry["message"] as? JsonObject)?.string("role") == "assistant") error("disk full")
        }
        val session = AgentSession(history, LoopConfig(model, ModelStream { request, _ ->
            if (rejected) use("edit") else {
                assertEquals(listOf("system", "user"), request.messages.map { it.role })
                reply("recovered")
            }
        }), listOf(tool("edit") { called++ }))
        val observed = mutableListOf<Message>()
        session.subscribe { event, _ -> if (event is AgentEvent.MessageEnd) observed.add(event.message) }
        assertEquals("disk full", assertFailsWith<IllegalStateException> { session.prompt("update") }.message)
        assertEquals(observed, session.state.messages)
        assertEquals(history.buildSessionContext().messages, observed.map { it.fields })
        assertEquals(0, called)
        assertFalse(session.isBusy)
        rejected = false
        assertEquals("recovered", session.resume().last().text)
        assertFailsWith<IllegalStateException> { history.newSession() }
    }

    @Test fun existingObserversCannotSeeACommitRejectedByTheJournal() = runTest {
        val config = LoopConfig(model, ModelStream { _, _ -> reply("answer") })
        val agent = Agent(config)
        val visible = mutableListOf<String>()
        agent.subscribe { event, _ -> if (event is AgentEvent.MessageEnd) visible.add(event.message.role) }
        val first = AgentSession(history, config, existingAgent = agent)
        val other = SessionManager.inMemory()
        assertFailsWith<IllegalStateException> { AgentSession(other, config, existingAgent = agent) }
        history.attachJournal { entry ->
            assertEquals(history.entryCount, agent.state.messages.size)
            if (entry.getValue("message").jsonObject.string("role") == "assistant") error("storage unavailable")
        }
        assertFailsWith<IllegalStateException> { first.prompt("start") }
        assertEquals(listOf("user"), visible)
        assertEquals(1, history.entryCount)
        first.dispose()
        agent.followUp(Message.user("private input"))
        val next = AgentSession(other, config, existingAgent = agent)
        assertTrue(next.state.messages.isEmpty())
        assertFalse(next.hasQueuedMessages())
        next.prompt("next")
        assertEquals(2, other.entryCount)
        assertEquals(1, history.entryCount)
    }

    @Test fun requestPromptOverridePreservesToolsAndNeverEntersTheJournal() = runTest {
        val requests = mutableListOf<List<Message>>()
        var forced: String? = null
        var mode = false
        val session = AgentSession(history, LoopConfig(model, ModelStream { request, _ ->
            requests.add(request.messages)
            reply("ok")
        }), listOf(tool("read")), systemSections = {
            buildJsonObject {
                put("preamble", "instructions")
                if (mode) put("plan", "plan only")
            }
        }, forceSystemPrompt = { forced })
        session.prompt("one")
        forced = "for one request only"
        mode = true
        session.prompt("two")
        forced = null
        mode = false
        session.prompt("three")
        assertEquals(listOf(1, 1, 3), requests.map { list -> list.count { it.role == "system" } })
        assertEquals("for one request only", Transcript.systemPrompt(requests[1]))
        assertEquals("instructions", Transcript.systemPrompt(requests.last()))
        assertEquals(requests.first().first().fields["timestamp"], requests[1].first().fields["timestamp"])
        assertEquals(setOf("read"), Transcript.tools(requests[1]).keys)
        assertFalse(history.getEntries().toString().contains("for one request only"))
    }

    @Test fun retriesOnlyFromTheLastResultAndOmitsTheFailedMessageFromTheProjection() = runTest {
        var writes = 0
        var requests = 0
        val events = mutableListOf<RetryEvent>()
        val session = AgentSession(history, LoopConfig(model, ModelStream { request, _ ->
            when (++requests) {
                1 -> use("edit")
                2 -> failure("overloaded")
                else -> {
                    assertEquals(listOf("system", "user", "assistant", "toolResult"), request.messages.map { it.role })
                    assertEquals("saved", request.messages.last().text)
                    reply("complete")
                }
            }
        }), listOf(tool("edit") { writes++ }), retryPolicy = RetryPolicy(baseDelayMs = 2))
        session.subscribeRetry { events.add(it) }
        val messages = session.prompt("edit")
        assertEquals(1, writes)
        assertEquals(3, requests)
        assertEquals(1, messages.count { it.stopReason == StopReason.ERROR })
        assertEquals("complete", messages.last().text)
        assertTrue(history.getEntries().any { it.string("type") == "context_edit" })
        assertTrue(session.state.messages.none { it.stopReason == StopReason.ERROR })
        assertEquals(RetryEvent.Finished(true, 1), events.last())
        assertEquals(3, session.stats().assistantMessages)
    }

    @Test fun cancellationDuringBackoffKeepsOwnershipUntilCallbacksFinish() = runTest {
        var calls = 0
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val session = AgentSession(history, LoopConfig(model, ModelStream { _, _ ->
            calls++
            failure("network error")
        }), retryPolicy = RetryPolicy(baseDelayMs = 60_000))
        session.subscribeRetry {
            if (it is RetryEvent.Scheduled) waiting.complete(Unit)
            if (it is RetryEvent.Finished) release.await()
        }
        val run = async { session.prompt("test") }
        waiting.await()
        assertTrue(session.isRetrying)
        val idle = async(start = CoroutineStart.UNDISPATCHED) { session.waitForIdle() }
        session.abort()
        assertFailsWith<IllegalStateException> { session.prompt("racing") }
        assertFalse(idle.isCompleted)
        release.complete(Unit)
        assertEquals(StopReason.ABORTED, run.await().last().stopReason)
        idle.await()
        assertFalse(session.isBusy)
        assertEquals(1, calls)
    }

    @Test fun oneOverflowRecoveryUsesSummaryAndNeverLoops() = runTest {
        history.appendMessage(Message.user("prior").fields)
        history.appendMessage(reply("answer").fields)
        var requests = 0
        val summaries = mutableListOf<String>()
        val events = mutableListOf<CompactionEvent>()
        val session = AgentSession(history, LoopConfig(model, ModelStream { request, _ ->
            if (++requests > 1) {
                assertTrue(request.messages.any { "summary" in it.text })
                assertTrue(request.messages.none { it.stopReason == StopReason.ERROR })
            }
            failure("prompt is too long")
        }), compaction = CompactionPolicy(Summarizer { prompt, _ ->
            summaries.add(prompt)
            reply("summary")
        }, CompactionSettings(keepRecentTokens = 1)), retryPolicy = RetryPolicy())
        session.subscribeCompaction { events.add(it) }
        assertEquals(StopReason.ERROR, session.prompt("next").last().stopReason)
        assertEquals(2, requests)
        // The tiny keep budget splits a turn. History and prefix are summarized separately in one checkpoint.
        assertEquals(2, summaries.size)
        assertContains(summaries.first(), "prior")
        assertContains(summaries.last(), "next")
        assertEquals(1, history.getEntries().count { it.string("type") == "compaction" })
        assertEquals(1, events.filterIsInstance<CompactionEvent.Start>().size)
        val finished = events.filterIsInstance<CompactionEvent.End>()
        assertTrue(finished.first().willRetry)
        assertContains(assertNotNull(finished.last().errorMessage), "after one")
    }

    @Test fun cancellationDuringPreflightCompactionCannotSendOrCommitHalfASummary() = runTest {
        history.appendMessage(Message.user("start").fields)
        history.appendMessage(reply("long answer").fields)
        val entered = CompletableDeferred<Unit>()
        var requests = 0
        var summaries = 0
        val session = AgentSession(history, LoopConfig(model, ModelStream { _, _ ->
            requests++
            reply("after")
        }), compaction = CompactionPolicy(Summarizer { _, _ ->
            if (++summaries == 1) {
                entered.complete(Unit)
                awaitCancellation()
            }
            reply("summary")
        }, CompactionSettings(keepRecentTokens = 1), contextWindow = 10))
        val run = async { session.prompt("no send") }
        entered.await()
        assertTrue(session.isBusy)
        assertFailsWith<IllegalStateException> { session.setTools(emptyList()) }
        val idle = async(start = CoroutineStart.UNDISPATCHED) { session.waitForIdle() }
        assertFalse(idle.isCompleted)
        session.abort()
        assertEquals(StopReason.ABORTED, run.await().last().stopReason)
        idle.await()
        assertEquals(0, requests)
        assertEquals(0, history.getEntries().count { it.string("type") == "compaction" })
        assertFalse(session.isBusy)
        assertEquals("after", session.prompt("again").last().text)
        assertEquals(1, requests)
    }

    @Test fun abortDuringOverflowCompactionResolvesWithoutRetry() = runTest {
        history.appendMessage(Message.user("prior").fields)
        history.appendMessage(reply("answer").fields)
        val entered = CompletableDeferred<Unit>()
        var requests = 0
        var summaries = 0
        val session = AgentSession(history, LoopConfig(model, ModelStream { _, _ ->
            requests++
            if (requests == 1) failure("prompt is too long") else reply("after")
        }), compaction = CompactionPolicy(Summarizer { _, _ ->
            if (++summaries == 1) {
                entered.complete(Unit)
                awaitCancellation()
            }
            reply("summary")
        }, CompactionSettings(keepRecentTokens = 1)))
        val run = async { session.prompt("next") }
        entered.await()
        session.abort()
        assertEquals(StopReason.ERROR, run.await().last().stopReason)
        session.waitForIdle()
        assertEquals(1, requests)
        assertEquals(0, history.getEntries().count { it.string("type") == "compaction" })
        assertEquals("after", session.prompt("again").last().text)
    }

    @Test fun jobCancellationDuringAutoCompactionStillPropagates() = runTest {
        history.appendMessage(Message.user("start").fields)
        history.appendMessage(reply("long answer").fields)
        val entered = CompletableDeferred<Unit>()
        val session = AgentSession(history, LoopConfig(model, ModelStream { _, _ -> fail("unexpected model call") }),
            compaction = CompactionPolicy(Summarizer { _, _ ->
                entered.complete(Unit)
                awaitCancellation()
            }, CompactionSettings(keepRecentTokens = 1), contextWindow = 10))
        val count = history.entryCount
        val run = async { session.prompt("no send") }
        entered.await()
        run.cancel()
        assertFailsWith<CancellationException> { run.await() }
        assertTrue(run.isCancelled)
        session.waitForIdle()
        assertEquals(count, history.entryCount)
        assertFalse(session.isBusy)
    }

    @Test fun updateListenerFailurePropagatesOutsideToolErrorHandling() = runTest {
        var requests = 0
        val session = AgentSession(history, LoopConfig(model, ModelStream { _, _ ->
            if (++requests == 1) use("stream") else reply("wrong")
        }), listOf(tool("stream") { update -> update(ToolResult.text("progress")) }))
        session.subscribe { event, _ ->
            if (event is AgentEvent.ToolUpdate) error("observer disconnected")
        }
        assertEquals("observer disconnected", assertFailsWith<IllegalStateException> { session.prompt("watch") }.message)
        assertEquals(1, requests)
        assertTrue(session.state.pendingToolCalls.isEmpty())
        assertFalse(session.isBusy)
    }
}
