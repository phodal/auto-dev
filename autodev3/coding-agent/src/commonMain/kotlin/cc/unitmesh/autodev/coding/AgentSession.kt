package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.compaction.*
import cc.unitmesh.autodev.coding.prompt.diffSystemPromptSections
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.coding.usage.getContextUsage
import cc.unitmesh.autodev.coding.usage.getSessionStats
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.*

/**
 * One writer owns the session tree. Resources, models and executable tools are supplied by the host.
 * A session never evaluates tool calls recovered from disk.
 */
class AgentSession(
    val manager: SessionManager,
    config: LoopConfig,
    tools: List<AgentTool> = emptyList(),
    private val systemPrompt: String? = null,
    compaction: CompactionPolicy? = null,
    steeringMode: QueueMode = QueueMode.ONE_AT_A_TIME,
    followUpMode: QueueMode = QueueMode.ONE_AT_A_TIME,
    private val systemSections: ((AgentState) -> JsonObject)? = null,
    private val retryPolicy: RetryPolicy? = null,
    existingAgent: Agent? = null
) {
    private class Work(val signal: AbortSignal) {
        val idle = CompletableDeferred<Unit>()
    }

    private val active = MutableStateFlow<Work?>(null)
    private val session = manager.sessionId
    private var settings = config
    private val agent = existingAgent ?: Agent(
        sessionConfig(config), steeringMode = steeringMode, followUpMode = followUpMode
    )
    private var compactionPolicy = compaction
    internal val recovery = SessionCompaction(manager, { compactionPolicy }, { state.model }) {
        agent.replaceMessages(history())
    }
    private val retryListeners = MutableStateFlow<Set<suspend (RetryEvent) -> Unit>>(emptySet())
    private val retry = MutableStateFlow(0)
    private var lastAssistantId: String? = null

    init {
        check(!agent.state.isStreaming) { "Cannot bind a running agent" }
        if (existingAgent != null) agent.configure(sessionConfig(config))
        agent.replaceTools(uniqueTools(tools))
        val restored = history()
        if (restored.isNotEmpty() || existingAgent == null) agent.replaceMessages(restored)
    }

    // The first prompt commits the loadout. Merely opening an empty session never changes its journal.
    private val unsubscribe = agent.subscribe { event, _ ->
        if (event is AgentEvent.MessageEnd) {
            val entry = manager.appendMessage(event.message.fields)
            if (event.message.role == "assistant") lastAssistantId = entry
        }
    }

    val state: AgentState get() = agent.state
    val states get() = agent.states
    val sessionId get() = session
    val signal get() = active.value?.signal
    val isBusy get() = active.value != null
    val isRetrying get() = retry.value > 0
    val retryAttempt get() = retry.value
    private val contextWindow get() = recovery.contextWindow
    fun contextUsage() = getContextUsage(manager, contextWindow)
    fun stats(sessionFile: String? = null) = getSessionStats(manager, contextWindow, sessionFile)
    private val disposed = MutableStateFlow(false)

    private fun history() = manager.buildSessionContext().messages.map(::Message)

    private fun uniqueTools(tools: List<AgentTool>): List<AgentTool> {
        require(tools.distinctBy { it.name }.size == tools.size) { "Duplicate tool registration" }
        return tools
    }

    private fun systemUpdate(messages: List<Message> = state.messages): Message? {
        val current = Transcript.currentSystem(messages)
        val content = if (current == null) systemPrompt.orEmpty() else ""
        val before = current?.fields?.get("sections") as? JsonObject ?: JsonObject(emptyMap())
        val patch = systemSections?.let { diffSystemPromptSections(before, it(state)) }
        if (patch == null && content.isEmpty()) return null
        return Message(buildJsonObject {
            put("role", "system")
            put("content", content)
            patch?.let { put("sections", it) }
            put("timestamp", nowMs())
        })
    }

    private fun sessionConfig(config: LoopConfig): LoopConfig = config.copy(
        sessionId = session,
        convertToLlm = { messages -> config.convertToLlm(codingMessages(messages)) },
        prepareNextTurn = { turn, signal ->
            recovery.beforeRequest(signal)
            // Rebuild from committed entries, including context edits made by session-bound extensions.
            val next = turn.copy(context = turn.context.copy(messages = history(), tools = state.tools))
            val update = config.prepareNextTurn(next, signal)
            val context = update?.context ?: next.context
            val changes = systemUpdate(context.messages)
            (update ?: TurnUpdate()).copy(
                context = context,
                messages = update?.messages.orEmpty() + listOfNotNull(changes)
            )
        }
    )

    private inline fun <T> exclusive(signal: AbortSignal = AbortSignal(), block: () -> T): T {
        val work = Work(signal)
        check(active.compareAndSet(null, work)) { "Session is busy. Use steer or followUp while running." }
        try {
            check(!disposed.value) { "Session has been disposed" }
            check(session == manager.sessionId) { "Session was replaced. Bind a new AgentSession." }
            return block()
        } finally {
            if (disposed.value) unsubscribe()
            active.value = null
            work.idle.complete(Unit)
        }
    }

    fun subscribe(listener: AgentListener) = agent.subscribe(listener)
    fun subscribeCompaction(listener: suspend (CompactionEvent) -> Unit) = recovery.subscribe(listener)
    fun subscribeRetry(listener: suspend (RetryEvent) -> Unit): () -> Unit {
        retryListeners.update { it + listener }
        return { retryListeners.update { it - listener } }
    }
    fun steer(message: Message) = agent.steer(message)
    fun followUp(message: Message) = agent.followUp(message)
    fun steeringMessages() = agent.steeringMessages()
    fun followUpMessages() = agent.followUpMessages()
    fun hasQueuedMessages() = agent.hasQueuedMessages()
    fun peekQueuedMessages() = agent.peekQueuedMessages()
    fun clearAllQueues() = agent.clearAllQueues()
    fun abort() { signal?.abort() }
    suspend fun waitForIdle() { active.value?.idle?.await() }

    fun dispose() {
        disposed.value = true
        abort()
        if (!isBusy) unsubscribe()
    }

    suspend fun prompt(text: String, signal: AbortSignal = AbortSignal()) =
        prompt(listOf(Message.user(text)), signal)

    suspend fun prompt(messages: List<Message>, signal: AbortSignal = AbortSignal()): List<Message> =
        exclusive(signal) { run(messages, signal) }

    suspend fun resume(signal: AbortSignal = AbortSignal()): List<Message> =
        exclusive(signal) { run(null, signal) }

    private suspend fun run(input: List<Message>?, signal: AbortSignal): List<Message> {
        val messages = mutableListOf<Message>()
        try {
            recovery.begin()
            if (input != null) recovery.beforeRequest(signal)
            var pending = input
            suspend fun respond() = retryAssistantCall(retryPolicy, signal, { event ->
                if (event is RetryEvent.Scheduled) {
                    retry.value = event.attempt
                    // Keep failures in raw history. Retry with the exact context after the last completed tool.
                    manager.appendContextEdit(checkNotNull(lastAssistantId), null)
                    agent.replaceMessages(history())
                }
                if (event is RetryEvent.Finished) retry.value = 0
                for (listener in retryListeners.value) listener(event)
            }) {
                val update = if (pending != null || state.messages.lastOrNull()?.role in listOf("user", "toolResult")) {
                    systemUpdate()
                } else null
                val batch = if (pending == null && update == null) agent.resume(signal)
                    else agent.prompt(listOfNotNull(update) + pending.orEmpty(), signal)
                pending = null
                messages.addAll(batch)
                batch.last { it.role == "assistant" }
            }
            do {
                val answer = respond()
                if (answer.stopReason == StopReason.ABORTED && messages.lastOrNull() != answer) messages.add(answer)
                if (signal.aborted || messages.lastOrNull()?.role != "assistant") break
                val resume = recovery.check(answer, state.messages) { reason, willRetry ->
                    recovery.compact(reason, willRetry, signal) != null && (willRetry || agent.hasQueuedMessages())
                }
            } while (resume && !signal.aborted)
            return messages
        } catch (failure: Throwable) {
            // A failed durable append must never leak an uncommitted message into the next request.
            agent.replaceMessages(history())
            throw failure
        } finally {
            retry.value = 0
        }
    }

    fun setTools(tools: List<AgentTool>) = exclusive { agent.replaceTools(uniqueTools(tools)) }
    fun setCompactionPolicy(policy: CompactionPolicy?) = exclusive { compactionPolicy = policy }

    fun setModel(model: Model, thinkingLevel: String = state.thinkingLevel) = exclusive {
        if (state.model != model) manager.appendModelChange(model.provider, model.id)
        if (state.thinkingLevel != thinkingLevel) manager.appendThinkingLevelChange(thinkingLevel)
        settings = settings.copy(model = model, thinkingLevel = thinkingLevel)
        agent.configure(sessionConfig(settings))
    }

    fun switchBranch(entryId: String) = exclusive {
        manager.branch(entryId)
        agent.clearAllQueues()
        agent.replaceMessages(history())
    }

    fun editContext(entryId: String, replacement: JsonObject?) = exclusive {
        val editId = manager.appendContextEdit(entryId, replacement)
        agent.replaceMessages(history())
        editId
    }

    suspend fun compact(instructions: String? = null, signal: AbortSignal = AbortSignal()): CompactionResult? = exclusive(signal) {
        recovery.compact(CompactionReason.MANUAL, false, signal, instructions)
    }

    internal suspend fun compactNow(reason: CompactionReason, willRetry: Boolean, signal: AbortSignal): Boolean =
        exclusive(signal) { recovery.compact(reason, willRetry, signal) != null && (willRetry || hasQueuedMessages()) }
}
