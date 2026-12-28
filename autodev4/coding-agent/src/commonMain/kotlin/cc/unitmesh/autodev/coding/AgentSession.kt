package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.estimate.effectiveLevel
import cc.unitmesh.autodev.coding.compaction.*
import cc.unitmesh.autodev.coding.nested.SessionNestedCalls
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
    existingAgent: Agent? = null,
    hooks: SessionHooks? = null,
    private val forceSystemPrompt: (() -> String?)? = null,
    private val lookupModel: ((String, String) -> Model?)? = null,
    private val projectBranch: () -> cc.unitmesh.autodev.coding.session.SessionProjection = { manager.buildSessionProjection() }
) {
    private class Work(val signal: AbortSignal) {
        val idle = CompletableDeferred<Unit>()
    }

    private val active = MutableStateFlow<Work?>(null)
    private val session = manager.sessionId
    private var settings = config
    private val nested = SessionNestedCalls(
        context = { AgentContext(state.messages, state.tools) },
        config = { settings },
        emit = ::emitNested
    )
    private val agent: Agent = existingAgent ?: Agent(
        sessionConfig(config), steeringMode = steeringMode, followUpMode = followUpMode
    )
    private var compactionPolicy = compaction
    internal val recovery = SessionCompaction(manager, { compactionPolicy }, { state.model }, lookupModel, projectBranch) {
        agent.replaceMessages(history())
    }
    private val retryListeners = MutableStateFlow<Set<suspend (RetryEvent) -> Unit>>(emptySet())
    private val retry = MutableStateFlow(0)
    private var lastAssistantId: String? = null
    private var endedByHost = false
    private val boundaries = SessionBoundaries(manager, agent, hooks)
    val isBeforeSettle get() = boundaries.settling

    private val unsubscribe: () -> Unit

    init {
        check(!agent.state.isStreaming) { "Cannot bind a running agent" }
        val initialTools = uniqueTools(tools)
        val restored = history()
        val releaseJournal = agent.attachJournal { message ->
            check(session == manager.sessionId) { "Session was replaced. Bind a new AgentSession." }
            val entry = if (message.role == "custom") {
                manager.appendCustomMessageEntry(
                    requireNotNull(message.fields.string("customType")), message.content,
                    message.fields["display"] == JsonPrimitive(true), message.fields["details"]
                )
            } else manager.appendMessage(message.fields)
            if (message.role == "assistant") lastAssistantId = entry
        }
        val releaseBoundary = agent.subscribe { event, _ ->
            // Synthetic failures can bypass finishTurn. They still have a durable assistant entry.
            if (event is AgentEvent.TurnEnd) boundaries.turnEnd(event.message, event.toolResults, lastAssistantId)
        }
        unsubscribe = { releaseBoundary(); releaseJournal() }
        if (existingAgent != null) {
            agent.configure(sessionConfig(config))
            agent.clearAllQueues()
        }
        agent.replaceTools(initialTools)
        // A caller-supplied constructor baseline may seed the first turn. Never inherit prior turns.
        agent.replaceMessages(restored.ifEmpty { listOfNotNull(existingAgent?.initialSystem) })
    }

    val state: AgentState get() = agent.state
    val states get() = agent.states
    val sessionId get() = session
    val signal get() = active.value?.signal
    val isBusy get() = active.value != null
    val isRetrying get() = retry.value > 0
    val retryAttempt get() = retry.value
    fun willRetry(messages: List<Message>): Boolean {
        val last = messages.lastOrNull { it.role == "assistant" } ?: return false
        return signal?.aborted == false && retryPolicy?.shouldRetry(last, retryAttempt) == true
    }
    private val contextWindow: Int? get() {
        compactionPolicy?.contextWindow?.let { return it }
        val selected = state.model
        if (isVirtualModel(selected)) {
            val latest = findLatestResponse(state.messages.map { it.fields })
            val provider = latest?.string("provider")
            val id = latest?.string("model")
            val physical = if (provider != null && id != null) lookupModel?.invoke(provider, id) else null
            if (physical != null && !isVirtualModel(physical)) {
                return physical.fields.string("contextWindow")?.toIntOrNull()
            }
        }
        return recovery.contextWindow
    }
    fun contextUsage() = getContextUsage(manager, contextWindow)
    fun stats(sessionFile: String? = null) = getSessionStats(manager, contextWindow, sessionFile)
    fun getLastAssistantText(): String? {
        val reply = state.messages.lastOrNull { message ->
            message.role == "assistant" && (message.stopReason == StopReason.STOP || message.text.isNotBlank())
        } ?: return null
        return contentText(reply.content, "").trim().ifEmpty { null }
    }
    private val disposed = MutableStateFlow(false)

    private fun history() = manager.buildSessionContext().messages.map(::Message)

    /** Rebuild the request projection without changing the session's virtual selection. */
    suspend fun prepareRoutedContext(context: AgentContext, physical: Model, signal: AbortSignal): AgentContext? {
        if (!recovery.beforeRequest(signal, physical)) return null
        return context.copy(messages = projectBranch().context.messages.map(::Message), tools = state.tools)
    }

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

    private suspend fun emitNested(parentId: String, event: AgentEvent) = agent.publishNestedToolEvent(parentId, event)

    private fun sessionConfig(config: LoopConfig): LoopConfig = config.copy(
        sessionId = session,
        hooks = nested.bind(config.hooks),
        prepareToolResult = { nested.attach(config.prepareToolResult(it)) },
        transformContext = { messages, signal ->
            val transformed = config.transformContext(messages, signal)
            val forced = forceSystemPrompt?.invoke()
            if (forced == null) transformed else Transcript.withSystemPrompt(transformed, forced)
        },
        convertToLlm = { messages -> config.convertToLlm(codingMessages(messages)) },
        finishTurn = { turn, signal ->
            val next = boundaries.turnEnd(turn.message, turn.toolResults, lastAssistantId)
            val action = config.finishTurn(turn, signal)
            endedByHost = action == TurnAction.END
            if (turn.message.stopReason in listOf(StopReason.TOOL_USE, StopReason.STOP)) recovery.begin()
            when {
                endedByHost -> TurnAction.END
                next -> TurnAction.CONTINUE
                else -> action
            }
        },
        prepareNextTurn = { turn, signal ->
            recovery.beforeRequest(signal)
            // Rebuild from committed entries, including context edits made by session-bound extensions.
            val messages = if (isVirtualModel(state.model)) projectBranch().context.messages.map(::Message) else history()
            val next = turn.copy(context = turn.context.copy(messages = messages, tools = state.tools))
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
    internal fun deferCustomMessage(message: Message) = boundaries.defer(message)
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
            boundaries.begin()
            endedByHost = false
            if (manager.entryCount > 0) agent.replaceMessages(history())
            if (input != null) {
                recovery.beforePrompt(signal)
                lookupModel?.let { manager.recordSelection(state.model, it) }
                val stored = manager.buildSessionContext().thinkingLevel
                if (effectiveLevel(state.model, stored) != effectiveLevel(state.model, state.thinkingLevel)) {
                    manager.appendThinkingLevelChange(state.thinkingLevel)
                }
            }
            var pending = input
            suspend fun respond() = retryAssistantCall(retryPolicy, signal, { event ->
                if (event is RetryEvent.Scheduled) {
                    retry.value = event.attempt
                    // Keep failures in raw history. Retry with the exact context after the last completed tool.
                    manager.appendContextEdit(checkNotNull(lastAssistantId), null)
                    agent.replaceMessages(history())
                }
                if (event is RetryEvent.Finished) retry.value = 0
                val outgoing = if (event is RetryEvent.Finished && signal.aborted) {
                    event.copy(success = false, error = "Retry cancelled")
                } else event
                for (listener in retryListeners.value) listener(outgoing)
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
                val resume = recovery.check(answer, state.messages, sourceId = lastAssistantId, live = true) { reason, willRetry ->
                    recovery.compact(reason, willRetry, signal) != null && (willRetry || agent.hasQueuedMessages())
                }
                val lateInput = !resume && !endedByHost && answer.stopReason == StopReason.STOP &&
                    boundaries.beforeSettle(answer)
            } while ((resume || lateInput) && !signal.aborted)
            return messages
        } catch (failure: Throwable) {
            // A failed durable append must never leak an uncommitted message into the next request.
            agent.replaceMessages(history())
            throw failure
        } finally {
            nested.clear()
            retry.value = 0
        }
    }

    fun setTools(tools: List<AgentTool>) = exclusive { agent.replaceTools(uniqueTools(tools)) }
    /** The current tool batch retains its snapshot. The new loadout is projected on the next request. */
    internal fun updateRunTools(tools: List<AgentTool>) {
        check(state.isStreaming && isBusy)
        agent.replaceTools(uniqueTools(tools))
    }
    fun setCompactionPolicy(policy: CompactionPolicy?) = exclusive { compactionPolicy = policy }

    fun refreshContext() = exclusive { agent.replaceMessages(history()) }

    fun appendBashResult(message: Message) = exclusive {
        require(message.role == "bashExecution")
        manager.appendMessage(message.fields)
        agent.replaceMessages(history())
    }

    fun appendCustomMessage(message: Message) = exclusive {
        require(message.role == "custom")
        manager.appendCustomMessageEntry(
            requireNotNull(message.fields.string("customType")), message.content,
            message.fields["display"] == JsonPrimitive(true), message.fields["details"]
        )
        agent.replaceMessages(history())
    }

    fun setModel(model: Model, thinkingLevel: String = state.thinkingLevel) = exclusive {
        if (state.model != model) manager.appendModelChange(model.provider, model.id)
        if (state.thinkingLevel != thinkingLevel) manager.appendThinkingLevelChange(thinkingLevel)
        configureModel(model, thinkingLevel)
    }

    // A registry update can change the endpoint without changing the user's model selection.
    internal fun refreshModel(model: Model) {
        require(model.provider == state.model.provider && model.id == state.model.id)
        configureModel(model, state.thinkingLevel)
    }

    private fun configureModel(model: Model, thinkingLevel: String) {
        settings = settings.copy(model = model, thinkingLevel = thinkingLevel)
        agent.configure(sessionConfig(settings))
    }

    fun switchBranch(entryId: String) = exclusive {
        manager.branch(entryId)
        agent.clearAllQueues()
        agent.replaceMessages(history())
    }

    suspend fun navigateTree(
        targetId: String,
        options: NavigationOptions = NavigationOptions(),
        summarizer: Summarizer? = compactionPolicy?.summarizer,
        signal: AbortSignal = AbortSignal(),
        prepare: suspend (TreePreparation) -> TreeDecision = { TreeDecision() }
    ): NavigationResult = exclusive(signal) {
        val previous = manager.leafId
        try {
            manager.navigate(targetId, options, summarizer, signal, prepare)
        } finally {
            if (manager.leafId != previous) {
                agent.clearAllQueues()
                agent.replaceMessages(history())
            }
        }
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
        exclusive(signal) {
            try {
                recovery.compact(reason, willRetry, signal) != null && (willRetry || hasQueuedMessages())
            } catch (failure: Exception) {
                if (!signal.aborted) throw failure
                false
            }
        }
}
