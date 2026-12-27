package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.*

class AgentEventStreamTest {
    private val model = Model("m", "test", "fixture")
    private val prompt = Message.user("test")

    @Test
    fun resultsAndEventsShareExactlyOneExecution() = runTest {
        var requests = 0
        val config = LoopConfig(model, ModelStream { _, emit ->
            requests++
            emit(AssistantFrame("start", Message.assistant(model, emptyList())))
            val text = "x".repeat(200)
            val fields = buildJsonObject {
                put("contentIndex", 0)
                put("delta", "x")
            }
            repeat(text.length) { index ->
                val snapshot = Message.assistant(model, listOf(textBlock(text.take(index + 1))))
                emit(AssistantFrame("text_delta", snapshot, fields))
            }
            Message.assistant(model, listOf(textBlock(text)))
        })
        val run = agentLoop(listOf(prompt), AgentContext(), config)
        val messages = run.result()
        assertEquals("x".repeat(200), messages.last().text)
        assertEquals(AgentEvent.AgentStart, run.events.first())
        val events = run.events.toList()
        assertEquals((1..200).toList(), events.filterIsInstance<AgentEvent.MessageUpdate>()
            .map { it.frame.partial.text.length })
        assertEquals(AgentEvent.AgentEnd(messages), events.last())
        assertEquals(messages, run.result())
        assertTrue(run.events.toList().isEmpty())
        assertEquals(1, requests)
    }

    @Test
    fun cancellationCanBeRequestedWhileWaitingForAnotherFrame() = runTest {
        val config = LoopConfig(model, ModelStream { request, _ ->
            request.signal.awaitAbort()
            Message.assistant(model, emptyList(), StopReason.ABORTED)
        })
        val run = agentLoopContinue(AgentContext(listOf(prompt)), config)
        assertEquals(AgentEvent.AgentStart, run.events.first())
        run.abort()
        val reply = run.result()
        assertEquals(StopReason.ABORTED, reply.single().stopReason)
        assertEquals(AgentEvent.AgentEnd(reply), run.events.toList().last())
    }

    @Test
    fun streamAndResultBothReportFailureWithoutCancellingTheParent() = runTest {
        val config = LoopConfig(model, ModelStream { _, _ -> error("stream failed") })
        assertFailsWith<IllegalArgumentException> { agentLoopContinue(AgentContext(), config) }
        val stream = agentLoopContinue(AgentContext(listOf(prompt)), config)
        assertEquals("stream failed", assertFailsWith<IllegalStateException> { stream.result() }.message)
        assertEquals("stream failed", assertFailsWith<IllegalStateException> { stream.events.toList() }.message)
        assertTrue(isActive)
    }

    @Test
    fun cancellingTheParentClosesBothWaiters() = runTest {
        val owner = Job(coroutineContext.job)
        val scope = CoroutineScope(coroutineContext + owner)
        val config = LoopConfig(model, ModelStream { _, _ -> awaitCancellation() })
        val stream = scope.agentLoopContinue(AgentContext(listOf(prompt)), config)
        owner.cancelAndJoin()
        assertFailsWith<CancellationException> { stream.result() }
        assertFailsWith<CancellationException> { stream.events.toList() }
    }
}
