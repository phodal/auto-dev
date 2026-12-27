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

private class InputQueue(initialMode: QueueMode) {
    private val selection = MutableStateFlow(initialMode)
    var mode: QueueMode
        get() = selection.value
        set(value) { selection.value = value }
    private val items = MutableStateFlow(emptyList<Message>())
    fun add(message: Message) = items.update { it + message }
    fun hasItems() = items.value.isNotEmpty()
    fun snapshot(): List<Message> = items.value.toList()
    fun peek(): List<Message> = if (mode == QueueMode.ALL) snapshot() else items.value.take(1)
    fun drain(): List<Message> {
        val all = mode == QueueMode.ALL
        val old = items.getAndUpdate { if (all) emptyList() else it.drop(1) }
        return if (all) old else old.take(1)
    }
    fun clear() { items.value = emptyList() }
}

typealias AgentListener = suspend (AgentEvent, AbortSignal) -> Unit

// Coroutine stack recovery may wrap an exception in another instance of its own type.
internal class ListenerFailure(val original: Throwable, val observer: Boolean = false) : Exception(original)

private class Subscription(val key: Any, val listener: AgentListener)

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
    private val listeners = MutableStateFlow<Set<Subscription>>(emptySet())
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
    fun subscribe(listener: AgentListener): () -> Unit = subscribe(listener, listener)

    // A bridge may wrap one host callback multiple times. Its identity is the subscription key.
    internal fun subscribe(key: Any, listener: AgentListener): () -> Unit {
        val registration = Subscription(key, listener)
        listeners.update { entries -> if (entries.any { it.key === key }) entries else entries + registration }
        return { listeners.update { entries -> entries.filterNotTo(linkedSetOf()) { it.key === key } } }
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
    fun hasQueuedMessages(): Boolean = steering.hasItems() || followUps.hasItems()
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

    internal suspend fun run(
        input: List<Message>?,
        signal: AbortSignal,
        initialContext: AgentContext? = null,
        hostFailureModel: (() -> Model)? = null
    ): List<Message> {
        val failure = if (input == null) "Agent is already processing. Wait for completion before continuing."
        else "Agent is already processing a prompt. Use steer() or followUp() to queue messages, or wait for completion."
        val run = claim(signal, failure)
        try {
            val snapshot = state
            val context = initialContext ?: AgentContext(snapshot.messages, snapshot.tools)
            var prompts = input
            var skipSteering = false
            if (input == null) {
                require(context.messages.any { it.role != "system" }) { "No messages to continue from" }
                if (context.messages.last().role == "assistant") {
                    val first = steering.drain()
                    skipSteering = first.isNotEmpty()
                    prompts = first.ifEmpty { followUps.drain() }
                    require(prompts.isNotEmpty()) { "Cannot continue from message role: assistant" }
                }
            }
            // Adopt the host's shallow snapshot with the streaming transition, including
            // newly assigned message objects that compare equal to the previous transcript.
            current.update { it.copy(
                isStreaming = true, streamingMessage = null, errorMessage = null,
                messages = initialContext?.messages ?: it.messages,
                tools = initialContext?.tools ?: it.tools
            ) }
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
            } catch (e: Throwable) {
                // A JS Error is a Throwable but not a Kotlin Exception. Only the standalone
                // host can opt into failure events for these errors and its own observers.
                val standalone = hostFailureModel != null && journal.value == null
                if (e !is Exception && !standalone) throw e
                if (e is ListenerFailure && (!e.observer || !standalone)) throw e.original
                val error = ((e as? ListenerFailure)?.original ?: e).userMessage()
                val model = hostFailureModel?.invoke() ?: snapshot.model
                val reason = if (signal.aborted) StopReason.ABORTED else StopReason.ERROR
                val message = Message.assistant(model, listOf(textBlock("")), reason, error = error)
                try {
                    send(AgentEvent.MessageStart(message))
                    send(AgentEvent.MessageEnd(message))
                    send(AgentEvent.TurnEnd(message, emptyList()))
                    send(AgentEvent.AgentEnd(listOf(message)))
                } catch (repeated: ListenerFailure) {
                    throw repeated.original
                }
                listOf(message)
            }
        } finally {
            current.update { it.copy(isStreaming = false, streamingMessage = null, pendingToolCalls = emptySet()) }
            release(run)
        }
    }

    /** Forward child progress to the same observers without creating a second transcript turn. */
    suspend fun publishNestedToolEvent(parentToolCallId: String, event: AgentEvent) {
        val activeSignal = checkNotNull(signal) { "There is no active run" }
        val nested = when (event) {
            is AgentEvent.ToolStart -> event.copy(parentToolCallId = parentToolCallId)
            is AgentEvent.ToolUpdate -> event.copy(parentToolCallId = parentToolCallId)
            is AgentEvent.ToolEnd -> event.copy(parentToolCallId = parentToolCallId)
            else -> error("Expected a tool event")
        }
        eventLock.withLock { notifyListeners(nested, activeSignal) }
    }

    // Persistence must succeed before any observer can see a completed message.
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
                is AgentEvent.TurnEnd -> {
                    val error = event.message.fields.string("errorMessage")
                    if (event.message.role == "assistant" && !error.isNullOrEmpty()) state.copy(errorMessage = error) else state
                }
                is AgentEvent.AgentEnd -> state.copy(streamingMessage = null)
                else -> state
            }
        }
        notifyListeners(event, signal)
    }

    private suspend fun notifyListeners(event: AgentEvent, signal: AbortSignal) {
        // Like a live ordered set, skip unsubscribed listeners and visit additions during delivery.
        var delivered: MutableSet<Subscription>? = null
        while (true) {
            val batch = listeners.value
            for (entry in batch) {
                if (entry !in listeners.value || delivered?.contains(entry) == true) continue
                try {
                    entry.listener(event, signal)
                } catch (e: Exception) {
                    throw ListenerFailure(e, observer = true)
                }
            }
            if (batch === listeners.value) break
            if (delivered == null) delivered = mutableSetOf()
            delivered.addAll(batch)
        }
    }
}
