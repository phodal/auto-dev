package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

data class AgentState(
    val model: Model,
    val thinkingLevel: String,
    val tools: List<AgentTool>,
    val messages: List<Message>,
    val isStreaming: Boolean = false,
    val streamingMessage: Message? = null,
    val pendingToolCalls: Set<String> = emptySet(),
    val errorMessage: String? = null
) {
    val systemPrompt: String get() = Transcript.systemPrompt(messages)
}

private class InputQueue(var mode: QueueMode) {
    private val items = MutableStateFlow(emptyList<Message>())
    fun add(message: Message) = items.update { it + message }
    fun snapshot(): List<Message> = items.value.toList()
    fun peek(): List<Message> = items.value.let { if (mode == QueueMode.ALL) it else it.take(1) }
    fun drain(): List<Message> {
        val all = mode == QueueMode.ALL
        val old = items.getAndUpdate { if (all) emptyList() else it.drop(1) }
        return if (all) old else old.take(1)
    }
    fun clear() { items.value = emptyList() }
}

typealias AgentListener = suspend (AgentEvent, AbortSignal) -> Unit

// Coroutine stack recovery may wrap an exception in another instance of its own type.
internal class ListenerFailure(val original: Throwable) : Exception(original)

/** One instance per live conversation. Each run freezes its executable context. */
class Agent(
    config: LoopConfig,
    messages: List<Message> = emptyList(),
    tools: List<AgentTool> = emptyList(),
    systemPrompt: String? = null,
    steeringMode: QueueMode = QueueMode.ONE_AT_A_TIME,
    followUpMode: QueueMode = QueueMode.ONE_AT_A_TIME
) {
    private class Run(val signal: AbortSignal) {
        val idle = CompletableDeferred<Unit>()
    }
    private val active = MutableStateFlow<Run?>(null)
    private val journal = MutableStateFlow<((Message) -> Unit)?>(null)
    private val listeners = MutableStateFlow<Set<AgentListener>>(emptySet())
    private val eventLock = Mutex()
    private val steering = InputQueue(steeringMode)
    private val followUps = InputQueue(followUpMode)
    private val settings = MutableStateFlow(config)
    private val bootstrap = Transcript.initial(systemPrompt, tools.map { it.declaration })
    private val current = MutableStateFlow(AgentState(
        config.model,
        config.thinkingLevel,
        tools.toList(),
        if (messages.firstOrNull()?.role == "system") messages.toList()
        else listOfNotNull(bootstrap) + messages
    ))
    val states: StateFlow<AgentState> = current.asStateFlow()
    val state: AgentState get() = states.value
    /** An untouched constructor declaration may seed the first request. Never adopt a previous conversation. */
    val initialSystem: Message? get() = bootstrap?.takeIf { state.messages.singleOrNull() === it }
    val signal: AbortSignal? get() = active.value?.signal
    var steeringMode: QueueMode
        get() = steering.mode
        set(value) { steering.mode = value }
    var followUpMode: QueueMode
        get() = followUps.mode
        set(value) { followUps.mode = value }

    fun configure(config: LoopConfig) {
        settings.value = config
        current.update { it.copy(model = config.model, thinkingLevel = config.thinkingLevel) }
    }

    fun replaceMessages(messages: List<Message>) { current.update { it.copy(messages = messages.toList()) } }
    fun replaceTools(tools: List<AgentTool>) { current.update { it.copy(tools = tools.toList()) } }
    fun subscribe(listener: AgentListener): () -> Unit {
        listeners.update { it + listener }
        return { listeners.update { it - listener } }
    }

    /** A session owns this sink. A completed message must be durable before observers can see it in state. */
    fun attachJournal(write: (Message) -> Unit): () -> Unit {
        check(journal.compareAndSet(null, write)) { "Agent is already bound to a journal" }
        return { journal.compareAndSet(write, null) }
    }

    fun steer(message: Message) = steering.add(message)
    fun followUp(message: Message) = followUps.add(message)
    fun clearSteeringQueue() = steering.clear()
    fun clearFollowUpQueue() = followUps.clear()
    fun clearAllQueues() {
        clearSteeringQueue()
        clearFollowUpQueue()
    }
    fun peekQueuedMessages(): List<Message> = steering.peek().ifEmpty { followUps.peek() }
    fun steeringMessages() = steering.snapshot()
    fun followUpMessages() = followUps.snapshot()
    fun hasQueuedMessages(): Boolean = peekQueuedMessages().isNotEmpty()
    fun abort() { signal?.abort() }
    suspend fun waitForIdle() { active.value?.idle?.await() }

    fun reset() {
        val run = claim(AbortSignal(), "Agent is already processing. Wait for completion before resetting.")
        try {
            current.update { state ->
                val baseline = Transcript.currentSystem(state.messages)
                AgentState(state.model, state.thinkingLevel, state.tools, listOfNotNull(baseline))
            }
            clearAllQueues()
        } finally {
            release(run)
        }
    }

    suspend fun prompt(text: String, images: List<JsonObject> = emptyList()): List<Message> =
        prompt(listOf(Message.user(text, images)))

    suspend fun prompt(messages: List<Message>, signal: AbortSignal = AbortSignal()): List<Message> =
        run(messages, signal)

    suspend fun resume(signal: AbortSignal = AbortSignal()): List<Message> = run(null, signal)

    private fun claim(signal: AbortSignal, failure: String): Run = Run(signal).also {
        check(active.compareAndSet(null, it)) { failure }
    }

    private fun release(run: Run) {
        active.compareAndSet(run, null)
        run.idle.complete(Unit)
    }

    private suspend fun run(input: List<Message>?, signal: AbortSignal): List<Message> {
        val failure = if (input == null) "Agent is already processing. Wait for completion before continuing."
        else "Agent is already processing a prompt. Use steer() or followUp() to queue messages, or wait for completion."
        val run = claim(signal, failure)
        try {
            val snapshot = state
            var prompts = input
            var skipSteering = false
            if (input == null) {
                require(snapshot.messages.any { it.role != "system" }) { "No messages to continue from" }
                if (snapshot.messages.last().role == "assistant") {
                    val first = steering.drain()
                    skipSteering = first.isNotEmpty()
                    prompts = first.ifEmpty { followUps.drain() }
                    require(prompts.isNotEmpty()) { "Cannot continue from message role: assistant" }
                }
            }
            current.update { it.copy(isStreaming = true, streamingMessage = null, errorMessage = null) }
            val context = AgentContext(snapshot.messages, snapshot.tools)
            val config = settings.value.copy(
                steering = {
                    if (skipSteering) {
                        skipSteering = false
                        emptyList()
                    } else steering.drain()
                },
                followUp = { followUps.drain() }
            )
            val send: EventSink = { event -> publish(event, signal) }
            return try {
                if (prompts == null) runAgentLoopContinue(context, config, signal, send)
                else runAgentLoop(prompts, context, config, signal, send)
            } catch (e: ListenerFailure) {
                throw e.original
            } catch (e: Exception) {
                val reason = if (signal.aborted) StopReason.ABORTED else StopReason.ERROR
                val message = Message.assistant(snapshot.model, listOf(textBlock("")), reason, error = e.userMessage())
                send(AgentEvent.MessageStart(message))
                send(AgentEvent.MessageEnd(message))
                send(AgentEvent.TurnEnd(message, emptyList()))
                send(AgentEvent.AgentEnd(listOf(message)))
                listOf(message)
            }
        } finally {
            current.update { it.copy(isStreaming = false, streamingMessage = null, pendingToolCalls = emptySet()) }
            release(run)
        }
    }

    // Persistence and observer failures are not model responses.
    private suspend fun publish(event: AgentEvent, signal: AbortSignal) = eventLock.withLock {
        if (event is AgentEvent.MessageEnd) {
            try {
                journal.value?.invoke(event.message)
            } catch (e: Exception) {
                throw ListenerFailure(e)
            }
        }
        current.update { state ->
            when (event) {
                is AgentEvent.MessageStart -> state.copy(streamingMessage = event.message)
                is AgentEvent.MessageUpdate -> state.copy(streamingMessage = event.frame.partial)
                is AgentEvent.MessageEnd -> state.copy(streamingMessage = null, messages = state.messages + event.message)
                is AgentEvent.ToolStart -> state.copy(pendingToolCalls = state.pendingToolCalls + event.call.id)
                is AgentEvent.ToolEnd -> state.copy(pendingToolCalls = state.pendingToolCalls - event.outcome.call.id)
                is AgentEvent.TurnEnd -> state.copy(errorMessage = event.message.fields.string("errorMessage") ?: state.errorMessage)
                is AgentEvent.AgentEnd -> state.copy(streamingMessage = null)
                else -> state
            }
        }
        for (listener in listeners.value) {
            try {
                listener(event, signal)
            } catch (e: Exception) {
                throw ListenerFailure(e)
            }
        }
    }
}
