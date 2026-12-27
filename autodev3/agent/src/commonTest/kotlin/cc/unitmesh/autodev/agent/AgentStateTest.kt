package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.*

class AgentStateTest {
    private val model = Model("unit", "local", "test")
    private fun response() = Message.assistant(model, listOf(textBlock("ok")))
    private fun config() = LoopConfig(model, ModelStream { _, _ -> response() })

    @Test fun listenersMayChangeMembershipDuringASuspendedDelivery() = runTest {
        val agent = Agent(config())
        val order = mutableListOf<String>()
        lateinit var remove: () -> Unit
        val first: AgentListener = { event, signal ->
            if (event == AgentEvent.AgentStart) {
                yield()
                assertSame(signal, agent.signal)
                remove()
                order += "first"
                agent.subscribe { next, active ->
                    if (next == AgentEvent.AgentStart) {
                        assertSame(agent.signal, active)
                        order += "added"
                    }
                }
            }
        }
        agent.subscribe(first)
        val unsubscribe = agent.subscribe(first)
        remove = agent.subscribe { _, _ -> order += "removed" }
        agent.subscribe { event, _ -> if (event == AgentEvent.AgentStart) order += "last" }
        agent.prompt("one")
        assertEquals(listOf("first", "last", "added"), order)
        unsubscribe()
        order.clear()
        agent.prompt("two")
        assertEquals(listOf("last", "added"), order)
    }

    @Test fun aContinuationConsumesOnlyTheSelectedBatchAndUsesUpdatedQueueModes() = runTest {
        val seen = mutableListOf<List<String>>()
        val agent = Agent(LoopConfig(model, ModelStream { request, _ ->
            seen += request.messages.filter { it.role == "user" }.map { it.text }
            response()
        }), messages = listOf(response()))
        agent.followUp(Message.user("d"))
        agent.followUp(Message.user("e"))
        for (text in listOf("a", "b", "c")) agent.steer(Message.user(text))
        assertEquals(listOf("a"), agent.peekQueuedMessages().map { it.text })
        agent.subscribe { event, _ ->
            if (event is AgentEvent.TurnEnd) {
                agent.steeringMode = QueueMode.ALL
                agent.followUpMode = QueueMode.ALL
            }
        }
        agent.resume()
        assertEquals(listOf(listOf("a"), listOf("a", "b", "c"), listOf("a", "b", "c", "d", "e")), seen)
        assertFalse(agent.hasQueuedMessages())
        assertFailsWith<IllegalArgumentException> { agent.resume() }
        assertNull(agent.signal)
    }

    @Test fun aJournalKeepsHostListenerFailuresOutOfTheTranscript() = runTest {
        val agent = Agent(config())
        val recorded = mutableListOf<Message>()
        agent.attachJournal { recorded += it }
        agent.subscribe { event, _ ->
            if (event is AgentEvent.MessageEnd) error("observer unavailable")
        }
        val failure = assertFailsWith<IllegalStateException> {
            agent.run(listOf(Message.user("one")), AbortSignal()) { model }
        }
        assertEquals("observer unavailable", failure.message)
        assertEquals(listOf("user"), recorded.map { it.role })
        assertEquals(recorded, agent.state.messages)
        assertFalse(agent.state.isStreaming)
        assertNull(agent.state.errorMessage)
    }

    @Test fun anAbortDuringDeliveryUsesTheSameSignalAndDoesNotPoisonTheNextRun() = runTest {
        val agent = Agent(config())
        val observed = mutableListOf<AbortSignal>()
        val stop = agent.subscribe { event, signal ->
            observed += signal
            if (event is AgentEvent.TurnStart) {
                agent.abort()
                error("stopped")
            }
        }
        val stopped = agent.run(listOf(Message.user("cancel")), AbortSignal()) { model }.single()
        assertEquals(StopReason.ABORTED, stopped.stopReason)
        assertTrue(observed.all { it === observed.first() && it.aborted })
        assertEquals("stopped", agent.state.errorMessage)
        stop()
        assertEquals(StopReason.STOP, agent.prompt("again").last().stopReason)
        assertNull(agent.state.errorMessage)
        assertNull(agent.signal)
    }
}
