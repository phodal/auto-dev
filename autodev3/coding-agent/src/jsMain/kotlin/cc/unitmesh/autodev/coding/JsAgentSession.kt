@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.compaction.CompactionResult
import cc.unitmesh.autodev.coding.compaction.modelSummarizer
import cc.unitmesh.autodev.coding.compaction.settings
import cc.unitmesh.autodev.coding.prompt.jsBuildSystemPrompt
import cc.unitmesh.autodev.coding.prompt.jsBuildSystemPromptSections
import cc.unitmesh.autodev.coding.tools.hideToolDeclarations
import cc.unitmesh.autodev.coding.session.JsSessionManager
import cc.unitmesh.autodev.coding.usage.jsGetContextUsage
import cc.unitmesh.autodev.coding.usage.jsGetSessionStats
import kotlin.js.Promise
import kotlin.js.json

private const val CONCURRENT =
    "Agent is already processing. Specify streamingBehavior ('steer' or 'followUp') to queue the message."

private fun CompactionResult.export() = json(
    "summary" to summary, "firstKeptEntryId" to firstKeptEntryId, "tokensBefore" to tokensBefore,
    "usage" to (usage?.let(::asJs) ?: undefined), "details" to asJs(details.toJson())
)

private fun compactionEvent(event: CompactionEvent): dynamic = when (event) {
    is CompactionEvent.Start -> json("type" to "compaction_start", "reason" to event.reason.name.lowercase())
    is CompactionEvent.End -> json(
        "type" to "compaction_end", "reason" to event.reason.name.lowercase(), "result" to (event.result?.export() ?: undefined),
        "aborted" to event.aborted, "willRetry" to event.willRetry, "errorMessage" to (event.errorMessage ?: undefined)
    )
}

private fun retryEvent(event: RetryEvent): dynamic = when (event) {
    is RetryEvent.Scheduled -> json(
        "type" to "auto_retry_start", "attempt" to event.attempt, "maxAttempts" to event.maxAttempts,
        "delayMs" to event.delayMs.toDouble(), "errorMessage" to event.error
    )
    is RetryEvent.Finished -> json(
        "type" to "auto_retry_end", "success" to event.success, "attempt" to event.attempt,
        "finalError" to (event.error ?: undefined)
    )
    RetryEvent.AttemptStart -> null
}

/** Session orchestration is shared with native hosts. Only host callbacks and live JS objects stay here. */
@JsExport
class JsAgentSession(private val options: dynamic) {
    val agent: JsAgent = options.agent
    val sessionManager: JsSessionManager = options.sessionManager
    val settingsManager: dynamic = options.settingsManager
    val cwd: String = options.cwd as? String ?: sessionManager.getCwd()
    val model: dynamic get() = agent.state.model
    val sessionId: String get() = sessionManager.getSessionId()
    val sessionFile: dynamic get() = sessionManager.getSessionFile()
    private val loader: dynamic = options.resourceLoader
    private val loaded: dynamic = if (loader?.getExtensions != null) loader.getExtensions() else null
    private val tools = JsSessionTools(options, loaded)
    private val presentation: dynamic = options.promptPresentation
    var _extensionRunner: dynamic = options.extensionRunner
    private var promptOptions: dynamic = undefined
    private val listeners = mutableSetOf<dynamic>()
    private var disposed = false
    private var preparing = false
    private var abortRequested = false
    private var queuedCount = 0
    private val nextTurn = mutableListOf<Message>()
    private val session: AgentSession
    private val calls: JsSessionToolRunner
    val extensionRunner: dynamic get() = _extensionRunner
    private val releaseAgent: () -> Unit
    private val releaseRetry: () -> Unit
    private val releaseCompaction: () -> Unit

    init {
        if (_extensionRunner == null && loaded != null) {
            _extensionRunner = JsSessionExtensions(this, loaded).runner()
        }
        if (options.extensionRunnerRef != null) options.extensionRunnerRef.current = _extensionRunner
        agent.options.sessionId = sessionId
        val config = agent.sessionConfig()
        calls = JsSessionToolRunner(this, tools, config) { event ->
            resolve(_emitExtensionEvent(event))
            emit(event)
        }
        agent.state.tools = calls.bind(tools.refresh(initial = true))
        session = AgentSession(
            sessionManager.current(), config.copy(hooks = calls.hooks(), transformContext = { messages, signal ->
                hideToolDeclarations(config.transformContext(messages, signal), tools.hidden)
            }, finalizeMessage = { original ->
                val message = calls.withNestedCalls(config.finalizeMessage(original))
                val raw = agent.values.event(AgentEvent.MessageEnd(message))
                val replacement = resolve(_emitExtensionEvent(raw))
                if (replacement?.role == null) message else {
                    require(replacement.role == message.role) { "An extension cannot change a message role" }
                    if (replacement.content == null) replacement.content = js("[]")
                    agent.values.message(replacement)
                }
            }), agent.values.tools(agent.state.tools),
            systemSections = { asObject(jsBuildSystemPromptSections(promptOptions ?: baseOptions(), presentation)) },
            forceSystemPrompt = { promptOptions?.forceSystemPrompt as? String },
            retryPolicy = if (settingsManager == null) null else retryPolicy(settingsManager.getRetrySettings()),
            compaction = compactionPolicy(),
            existingAgent = agent.core
        )
        agent.state.messages = agent.values.exports(session.state.messages)
        releaseAgent = session.subscribe { event, _ ->
            val raw = agent.values.event(event)
            if (event is AgentEvent.MessageStart && queuedCount != pendingMessageCount) queueChanged()
            if (event !is AgentEvent.MessageEnd) resolve(_emitExtensionEvent(raw))
            if (event is AgentEvent.AgentEnd) {
                calls.clear()
                raw.willRetry = session.willRetry(event.messages)
            }
            emit(raw)
        }
        releaseRetry = session.subscribeRetry { event ->
            val raw = retryEvent(event)
            if (raw != null) emit(raw)
        }
        releaseCompaction = session.subscribeCompaction { emit(compactionEvent(it)) }
    }

    private fun baseOptions(): dynamic {
        val snippets = js("Object.create(null)")
        val guidelines = js("Object.create(null)")
        for (tool in tools.info()) {
            if (tool.promptSnippet != null) snippets[tool.name] = tool.promptSnippet
            if (tool.promptGuidelines != null) guidelines[tool.name] = tool.promptGuidelines
        }
        return json(
            "cwd" to cwd, "model" to model, "selectedTools" to getActiveToolNames(),
            "toolSnippets" to snippets, "toolGuidelines" to guidelines, "sections" to js("Object.create(null)"),
            "hiddenTools" to tools.hidden.toTypedArray(), "promptGuidelines" to js("[]"),
            "customPrompt" to loader?.getSystemPrompt(),
            "appendSystemPrompt" to loader?.getAppendSystemPrompt()?.join("\n\n"),
            "contextFiles" to loader?.getAgentsFiles()?.agentsFiles, "skills" to loader?.getSkills()?.skills
        )
    }

    fun _emitExtensionEvent(event: dynamic): Promise<dynamic> = startPromise {
        val runner = _extensionRunner
        if (runner != null) {
            if (event.type == "message_end" && runner.emitMessageEnd != null) return@startPromise resolve(runner.emitMessageEnd(event))
            else if (runner.emit != null) resolve(runner.emit(event))
        }
        undefined
    }

    val isStreaming get() = agent.state.isStreaming
    val isRetrying get() = session.isRetrying
    val retryAttempt get() = session.retryAttempt
    val pendingMessageCount get() = getSteeringMessages().size + getFollowUpMessages().size
    val messages: dynamic get() = agent.state.messages
    val systemPrompt get() = renderPrompt(promptOptions ?: baseOptions())
    val thinkingLevel get() = agent.state.thinkingLevel
    internal fun renderPrompt(input: dynamic) = jsBuildSystemPrompt(input, presentation)
    fun getActiveToolNames(): Array<String> = tools.active.toTypedArray()
    fun getCallableToolNames(): Array<String> = tools.callable.toTypedArray()
    fun getAllTools(): Array<dynamic> = tools.info()
    fun getToolDefinition(name: String): dynamic = tools.definition(name)

    private fun install(update: () -> Array<dynamic>) {
        check(!disposed && !session.isBusy) { "Cannot change tools during a run" }
        val selected = calls.bind(update())
        session.setTools(agent.values.tools(selected))
        agent.state.tools = selected
    }

    fun setActiveToolsByName(names: Array<String>) = install { tools.select(names.toList()) }
    internal fun refreshTools() = install { tools.refresh(initial = false) }

    fun setModel(next: dynamic): Promise<dynamic> = startPromise {
        val previous = model
        session.setModel(agent.values.model(next))
        agent.state.model = next
        val event = json("type" to "model_select", "model" to next, "previousModel" to previous, "source" to "set")
        resolve(_emitExtensionEvent(event))
        undefined
    }

    fun setSteeringMode(mode: String) { agent.steeringMode = mode }
    fun setFollowUpMode(mode: String) { agent.followUpMode = mode }
    fun abortRetry() { if (isRetrying) session.abort() }
    fun bindExtensions(bindings: dynamic = undefined): Promise<dynamic> = startPromise {
        check(!disposed) { "Session has been disposed" }
        if (bindings?.uiContext != null && _extensionRunner?.setUIContext != null) {
            _extensionRunner.setUIContext(bindings.uiContext)
        }
        resolve(_emitExtensionEvent(json("type" to "session_start", "reason" to "startup")))
        undefined
    }
    fun getSteeringMessages() = session.steeringMessages().filter { it.role == "user" }.map { it.text }.toTypedArray()
    fun getFollowUpMessages() = session.followUpMessages().filter { it.role == "user" }.map { it.text }.toTypedArray()
    fun getContextUsage(): dynamic = jsGetContextUsage(sessionManager, model.contextWindow as? Int)
    fun getSessionStats(): dynamic = jsGetSessionStats(sessionManager, model.contextWindow as? Int)

    private fun compactionPolicy(manual: Boolean = false): CompactionPolicy? {
        val config = if (settingsManager?.getCompactionSettings == null) options.compaction
                     else settingsManager.getCompactionSettings(model)
        if (!manual && config == null) return null
        val current = agent.sessionConfig()
        return CompactionPolicy(
            modelSummarizer(current.model, current.stream, current.thinkingLevel, sessionId),
            settings(config), model.contextWindow as? Int
        )
    }

    fun compact(instructions: String? = null): Promise<dynamic> = startPromise {
        session.setCompactionPolicy(compactionPolicy(manual = true))
        var result: dynamic = undefined
        agent.managed { signal -> result = session.compact(instructions, signal)?.export() ?: undefined }
        result
    }

    fun _runAutoCompaction(reason: String, willRetry: Boolean): Promise<Boolean> = startPromise {
        session.setCompactionPolicy(compactionPolicy())
        var resume = false
        agent.managed { signal ->
            resume = session.compactNow(CompactionReason.valueOf(reason.uppercase()), willRetry, signal)
        }
        resume
    }

    fun _checkCompaction(message: dynamic, skipAbortedCheck: Boolean = true): Promise<Boolean> = startPromise {
        session.setCompactionPolicy(compactionPolicy())
        session.recovery.check(agent.values.message(message), agent.values.messages(messages), skipAbortedCheck) { reason, retry ->
            resolve(_runAutoCompaction(reason.name.lowercase(), retry)) == true
        }
    }

    fun subscribe(listener: dynamic): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    internal fun reportExtensionError(message: String?) {
        startPromise { emit(json("type" to "extension_error", "error" to message)) }
    }

    private suspend fun emit(event: dynamic) {
        for (listener in listeners.toList()) resolve(listener(event))
    }

    private suspend fun queueChanged() {
        queuedCount = pendingMessageCount
        emit(json("type" to "queue_update", "steering" to getSteeringMessages(), "followUp" to getFollowUpMessages()))
    }

    private fun command(text: String): dynamic {
        if (!text.startsWith("/") || _extensionRunner?.getCommand == null) return undefined
        return _extensionRunner.getCommand(text.drop(1).substringBefore(' '))
    }

    private suspend fun accept(text: String, images: dynamic, source: String, delivery: String?): Message? {
        check(!disposed) { "Session has been disposed" }
        val result = if (_extensionRunner?.emitInput == null) null else
            resolve(_extensionRunner.emitInput(text, images, source, delivery ?: undefined))
        if (result?.action == "handled") return null
        val parts = result?.images ?: images
        return Message.user(result?.text as? String ?: text, List(parts?.length as? Int ?: 0) { asObject(parts[it]) })
    }

    private suspend fun enqueue(text: String, images: dynamic, source: String, delivery: String): String {
        if (command(text) != null) {
            error("Extension command \"${text.substringBefore(' ')}\" cannot be queued. Use prompt() or execute the command when not streaming.")
        }
        val input = accept(text, images, source, delivery) ?: return "handled"
        if (delivery == "steer") session.steer(input) else session.followUp(input)
        queueChanged()
        return "queued"
    }

    fun steer(text: String, images: dynamic = undefined, options: dynamic = undefined): Promise<String> = startPromise {
        enqueue(text, images, options?.source as? String ?: "interactive", "steer")
    }

    fun followUp(text: String, images: dynamic = undefined, options: dynamic = undefined): Promise<String> = startPromise {
        enqueue(text, images, options?.source as? String ?: "interactive", "followUp")
    }

    private fun custom(extra: dynamic) = agent.values.message(json(
        "role" to "custom", "customType" to extra.customType, "content" to (extra.content ?: js("[]")),
        "display" to extra.display, "details" to extra.details, "timestamp" to nowMs().toDouble()
    ))

    fun sendCustomMessage(extra: dynamic, options: dynamic = undefined): Promise<dynamic> = startPromise {
        check(!disposed) { "Session has been disposed" }
        val message = custom(extra)
        when {
            options?.deliverAs == "nextTurn" -> nextTurn.add(message)
            session.isBusy || preparing -> if (options?.deliverAs == "followUp") session.followUp(message) else session.steer(message)
            options?.triggerTurn == true -> runPrompt(listOf(message))
            else -> {
                session.appendCustomMessage(message)
                agent.state.messages = agent.values.exports(session.state.messages)
            }
        }
        undefined
    }

    private suspend fun runPrompt(inputs: List<Message>) {
        agent.managed { signal ->
            if (abortRequested) agent.abort()
            session.prompt(inputs, signal)
        }
        val event = json("type" to "agent_settled", "aborted" to abortRequested)
        resolve(_emitExtensionEvent(event))
        emit(event)
    }

    fun prompt(text: String, params: dynamic = undefined): Promise<String> = startPromise {
        val delivery = params?.streamingBehavior as? String
        val source = params?.source as? String ?: "interactive"
        val images = params?.images
        val preflight = params?.preflightResult
        check(!disposed) { "Session has been disposed" }
        val action = command(text)
        if (action != null) {
            resolve(action.handler(text.substringAfter(' ', "").trim(), _extensionRunner.createContext()))
            if (preflight != null) preflight("handled")
            return@startPromise "handled"
        }
        if (preparing || session.isBusy) {
            check(delivery == "steer" || delivery == "followUp") { CONCURRENT }
            val outcome = enqueue(text, images, source, checkNotNull(delivery))
            if (preflight != null) preflight(outcome)
            return@startPromise outcome
        }
        preparing = true
        abortRequested = false
        try {
            val input = accept(text, images, source, delivery)
            if (input == null) {
                if (preflight != null) preflight("handled")
                return@startPromise "handled"
            }
            val trigger = json("messageType" to "user", "prompt" to input.text, "images" to images)
            promptOptions = baseOptions()
            val previous = getActiveToolNames().toList()
            val response = if (_extensionRunner?.emitBeforeAgentStart == null) null else
                resolve(_extensionRunner.emitBeforeAgentStart(trigger, promptOptions))
            if (response?.systemPromptOptions != null) promptOptions = response.systemPromptOptions
            val requested = toolNames(promptOptions.selectedTools)
            if (requested != null && requested != previous) setActiveToolsByName(requested.toTypedArray())
            promptOptions.selectedTools = getActiveToolNames()
            promptOptions.hiddenTools = tools.hidden.toTypedArray()
            promptOptions.model = model
            val added = response?.messages
            val inputs = listOf(input) + nextTurn + List(added?.length as? Int ?: 0) { custom(added[it]) }
            check(!disposed && sessionManager.current() === session.manager) { "Session was replaced" }
            session.setCompactionPolicy(compactionPolicy())
            if (preflight != null) preflight("started")
            nextTurn.clear()
            runPrompt(inputs)
            "started"
        } finally {
            preparing = false
            promptOptions = undefined
        }
    }

    fun abort(): Promise<dynamic> = startPromise {
        abortRequested = true
        session.abort()
        agent.abort()
        session.waitForIdle()
        undefined
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        session.dispose()
        agent.abort()
        releaseAgent()
        releaseRetry()
        releaseCompaction()
        listeners.clear()
        if (options.extensionRunnerRef?.current === _extensionRunner && options.extensionRunnerRef != null) {
            options.extensionRunnerRef.current = undefined
        }
        if (_extensionRunner?.invalidate != null) _extensionRunner.invalidate()
    }
}
