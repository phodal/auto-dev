@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.compaction.CompactionResult
import cc.unitmesh.autodev.coding.compaction.settings
import cc.unitmesh.autodev.coding.prompt.jsBuildSystemPrompt
import cc.unitmesh.autodev.coding.prompt.jsBuildSystemPromptSections
import cc.unitmesh.autodev.coding.tools.hideToolDeclarations
import cc.unitmesh.autodev.coding.session.JsSessionManager
import cc.unitmesh.autodev.coding.usage.jsGetContextUsage
import cc.unitmesh.autodev.coding.usage.jsGetSessionStats
import kotlin.js.Promise
import kotlin.js.json
import kotlinx.coroutines.CompletableDeferred

private const val CONCURRENT =
    "Agent is already processing. Specify streamingBehavior ('steer' or 'followUp') to queue the message."

private fun CompactionResult.export() = json(
    "summary" to summary, "firstKeptEntryId" to firstKeptEntryId, "tokensBefore" to tokensBefore,
    "usage" to (usage?.let(::asJs) ?: undefined), "details" to (storedDetails?.let(::asJs) ?: undefined),
    "estimatedTokensAfter" to (estimatedTokensAfter ?: undefined)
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
    val modelRuntime: dynamic = options.modelRuntime
    val cwd: String = options.cwd as? String ?: sessionManager.getCwd()
    val model: dynamic get() = agent.state.model
    val sessionId: String get() = sessionManager.getSessionId()
    val sessionFile: dynamic get() = sessionManager.getSessionFile()
    private val loader: dynamic = options.resourceLoader
    val resourceLoader: dynamic get() = loader
    val promptTemplates: dynamic get() = if (loader?.getPrompts == null) js("[]") else loader.getPrompts().prompts
    fun getUserMessagesForForking(): dynamic = sessionManager.current().messagesForForking()
        .map { (entryId, text) -> json("entryId" to entryId, "text" to text) }.toTypedArray()

    fun createReplacedSessionContext(): dynamic {
        fun active() = check(!disposed) { "Session has been disposed" }
        active()
        val context = when {
            _extensionRunner?.createCommandContext != null -> guardedContext(_extensionRunner.createCommandContext(), ::active)
            _extensionRunner?.createContext != null -> guardedContext(_extensionRunner.createContext(), ::active)
            else -> sessionContext(this, ::active)
        }
        return guardedContext(json(
            "sessionManager" to sessionView(sessionManager, ::active),
            "sendUserMessage" to { content: dynamic, args: dynamic -> sendUserMessage(content, args) },
            "sendMessage" to { message: dynamic, args: dynamic -> sendCustomMessage(message, args) }
        ), ::active, context)
    }
    private val resources = JsSessionResources(options)
    private var loaded: dynamic = if (loader?.getExtensions != null) loader.getExtensions() else null
    private val tools = JsSessionTools(options, loaded)
    private val presentation: dynamic = options.promptPresentation
    var _extensionRunner: dynamic = options.extensionRunner
    private var promptOptions: dynamic = undefined
    private val listeners = mutableSetOf<dynamic>()
    private var disposed = false
    private var preparing = false
    private var emittingSettlement = false
    private val afterSettlement = ArrayDeque<suspend () -> Unit>()
    private var runIdle: CompletableDeferred<Unit>? = null
    private var bindings: dynamic = undefined
    private val preflights = JsPendingInputs()
    private var manualCompaction = false
    private var manualEnd: CompactionEvent.End? = null
    private var compacting = false
    internal var compactionReason: String? = null
    private var navigation: Any? = null
    private var abortRequested = false
    private var livePrompt: dynamic = undefined
    private var queuedCount = 0
    private val nextTurn = mutableListOf<Message>()
    private val deferredBash = ArrayDeque<Message>()
    private val bash: dynamic
    private val session: AgentSession
    private val selection: JsModelSelection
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
        val config = agent.sessionConfig()
        calls = JsSessionToolRunner(this, tools, config) { event ->
            resolve(_emitExtensionEvent(event))
            emit(event)
        }
        agent.state.tools = calls.bind(tools.refresh(initial = true))
        session = AgentSession(
            sessionManager.current(), config.copy(hooks = calls.hooks(), prepareRequest = { context, model, level, signal ->
                agent.sessionConfig().prepareRequest(context, model, level, signal)
            }, transformContext = { messages, signal ->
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
            existingAgent = agent.core,
            hooks = sessionHooks()
        )
        selection = JsModelSelection(options, session) { event ->
            livePrompt = undefined
            resolve(_emitExtensionEvent(event))
        }
        bash = if (options.createSessionBash == null || tools.definition("bash") == null) null else options.createSessionBash(
            cwd, { event: dynamic -> startPromise { emit(event) } }, ::recordBashResult
        )
        agent.state.messages = agent.values.exports(session.state.messages)
        releaseAgent = session.subscribe { event, _ ->
            val raw = agent.values.event(event)
            if (event is AgentEvent.MessageStart && queuedCount != pendingMessageCount) queueChanged()
            if (event !is AgentEvent.MessageEnd && (event !is AgentEvent.TurnEnd || _extensionRunner?.emitBoundary == null)) {
                resolve(_emitExtensionEvent(raw))
            }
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
        releaseCompaction = session.subscribeCompaction {
            compacting = it is CompactionEvent.Start
            if (it is CompactionEvent.End) compactionFinished(it)
            if (it is CompactionEvent.End && it.reason == CompactionReason.MANUAL) manualEnd = it
            else emit(compactionEvent(it))
        }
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
    val systemPrompt get() = renderPrompt(getSystemPromptOptions())
    val thinkingLevel get() = agent.state.thinkingLevel
    fun getSystemPromptOptions(): dynamic {
        if (promptOptions != null) return promptOptions
        if (livePrompt == null) livePrompt = baseOptions()
        return livePrompt
    }
    internal fun renderPrompt(input: dynamic) = jsBuildSystemPrompt(input, presentation)
    fun getActiveToolNames(): Array<String> = tools.active.toTypedArray()
    fun getCallableToolNames(): Array<String> = tools.callable.toTypedArray()
    fun getAllTools(): Array<dynamic> = tools.info()
    fun getToolDefinition(name: String): dynamic = tools.definition(name)
    val sessionName: dynamic get() = sessionManager.getSessionName()
    fun setSessionName(name: String) {
        check(!disposed) { "Session has been disposed" }
        sessionManager.appendSessionInfo(name)
        val event = json("type" to "session_info_changed", "name" to sessionName)
        startPromise { emit(event); resolve(_emitExtensionEvent(event)) }
    }

    private fun install(update: () -> Array<dynamic>) {
        check(!disposed && (!session.isBusy || isStreaming)) { "Cannot change tools during session maintenance" }
        val selected = calls.bind(update())
        val definitions = agent.values.tools(selected)
        if (isStreaming) session.updateRunTools(definitions) else session.setTools(definitions)
        agent.state.tools = selected
        if (promptOptions != null) {
            promptOptions.selectedTools = getActiveToolNames()
            promptOptions.hiddenTools = tools.hidden.toTypedArray()
        }
        livePrompt = undefined
    }

    fun setActiveToolsByName(names: Array<String>) = install { tools.select(names.toList()) }
    internal fun refreshTools() = install { tools.refresh(initial = false) }

    fun setModel(next: dynamic, options: dynamic = undefined): Promise<dynamic> = startPromise {
        selection.setModel(next, options)
        undefined
    }

    fun cycleModel(direction: String = "forward"): Promise<dynamic> = startPromise { selection.cycleModel(direction) }
    fun setScopedModels(models: dynamic) = selection.setScopedModels(models)
    val scopedModels: Array<dynamic> get() = selection.scopedModels
    fun getAvailableThinkingLevels(): Array<String> = selection.getAvailableThinkingLevels()
    fun setThinkingLevel(level: String, options: dynamic = undefined) = selection.setThinkingLevel(level, options)
    fun cycleThinkingLevel(): dynamic = selection.cycleThinkingLevel()

    fun setSteeringMode(mode: String) { agent.steeringMode = mode }
    fun setFollowUpMode(mode: String) { agent.followUpMode = mode }
    fun abortRetry() { if (isRetrying) session.abort() }
    fun bindExtensions(bindings: dynamic = undefined): Promise<dynamic> = startPromise {
        check(!disposed) { "Session has been disposed" }
        this@JsAgentSession.bindings = bindings
        applyBindings(bindings)
        resolve(_emitExtensionEvent(options.sessionStartEvent ?: json("type" to "session_start", "reason" to "startup")))
        undefined
    }
    private fun applyBindings(bindings: dynamic) {
        if (bindings?.commandContextActions != null && _extensionRunner?.setCommandActions != null) {
            _extensionRunner.setCommandActions(bindings.commandContextActions)
        }
        if (bindings?.onError != null && _extensionRunner?.onError != null) _extensionRunner.onError(bindings.onError)
        if (bindings?.uiContext != null && _extensionRunner?.setUIContext != null) {
            _extensionRunner.setUIContext(bindings.uiContext)
        }
    }
    fun reload(): Promise<dynamic> = startPromise {
        check(!disposed) { "Session has been disposed" }
        check(!isCompacting) { "Wait for compaction to finish before reloading." }
        check(isIdle) { "Wait for the current response to finish before reloading." }
        resolve(_emitExtensionEvent(json("type" to "session_shutdown", "reason" to "reload")))
        if (settingsManager?.reload != null) resolve(settingsManager.reload())
        if (loader?.reload != null) resolve(loader.reload())
        val fresh = if (loader?.getExtensions != null) loader.getExtensions() else null
        if (options.extensionRunner == null) {
            if (loaded?.runtime !== fresh?.runtime && _extensionRunner?.invalidate != null) _extensionRunner.invalidate()
            else if (_extensionRunner?.detach != null) _extensionRunner.detach()
            loaded = fresh
            tools.replaceExtensions(fresh)
            _extensionRunner = if (fresh == null) undefined else JsSessionExtensions(this@JsAgentSession, fresh).runner()
            if (options.extensionRunnerRef != null) options.extensionRunnerRef.current = _extensionRunner
            applyBindings(bindings)
        }
        refreshTools()
        resolve(_emitExtensionEvent(json("type" to "session_start", "reason" to "reload")))
        undefined
    }
    fun getSteeringMessages() = session.steeringMessages().filter { it.role == "user" }.map { it.text }.toTypedArray()
    fun getFollowUpMessages() = session.followUpMessages().filter { it.role == "user" }.map { it.text }.toTypedArray()
    fun getContextUsage(): dynamic = jsGetContextUsage(sessionManager, model?.contextWindow as? Int)
    fun getSessionStats(): dynamic = jsGetSessionStats(sessionManager, model?.contextWindow as? Int)
    fun getLastAssistantText(): dynamic = session.getLastAssistantText() ?: undefined
    val isCompacting get() = navigation != null || manualCompaction || compacting
    val isIdle get() = !isCompacting && !session.isBusy && !preparing && !preflights.busy
    fun waitForIdle(): Promise<dynamic> = startPromise {
        preflights.await()
        if (!emittingSettlement) runIdle?.await()
        session.waitForIdle()
        undefined
    }
    fun refreshContext() {
        session.refreshContext()
        agent.state.messages = agent.values.exports(session.state.messages)
    }
    fun navigateTree(targetId: String, params: dynamic = undefined): Promise<dynamic> {
        if (isCompacting) return rejectBusy("Wait for the current compaction or tree navigation to finish before navigating the session tree.")
        if (!isIdle) return rejectBusy("Wait for the current response to finish before navigating the session tree.")
        val owner = Any()
        navigation = owner
        return startPromise {
            try {
                navigate(session, targetId, params) { navigation = null }
            } finally {
                if (navigation === owner) navigation = null
            }
        }
    }
    private fun rejectBusy(message: String): Promise<dynamic> = Promise.reject(js("new Error(message)"))
    fun abortBranchSummary() { if (navigation != null) { session.abort(); agent.abort() } }

    private fun compactionPolicy(manual: Boolean = false): CompactionPolicy? {
        val config = if (settingsManager?.getCompactionSettings == null) options.compaction
                     else settingsManager.getCompactionSettings(model)
        if (!manual && config == null) return null
        return CompactionPolicy(
            summaryStream(options.defaultStreamFn), settings(config), model?.contextWindow as? Int
        ) { preparation, reason, _, instructions, retry -> beforeCompact(preparation, reason, instructions, retry) }
    }

    fun compact(instructions: String? = null): Promise<dynamic> = startPromise {
        if (preparing || isStreaming) resolve(abort())
        check(isIdle) { "Cannot compact while the session is busy." }
        check(model != null) { "No model selected." }
        manualCompaction = true
        try {
            session.setCompactionPolicy(compactionPolicy(manual = true))
            var result: dynamic = undefined
            agent.managed { signal -> result = session.compact(instructions, signal)?.export() ?: undefined }
            result
        } finally {
            manualCompaction = false
            compacting = false
            val end = manualEnd
            manualEnd = null
            flushBash()
            if (end != null) emit(compactionEvent(end))
        }
    }

    fun abortCompaction() { if (manualCompaction || compacting) { session.abort(); agent.abort() } }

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
            val resume = resolve(_runAutoCompaction(reason.name.lowercase(), retry))
            resume == true
        }
    }

    fun subscribe(listener: dynamic): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    internal fun reportExtensionError(message: String?) {
        startPromise { emit(json("type" to "extension_error", "error" to message)) }
    }

    internal suspend fun notifySummaryRetry(event: dynamic) = emit(event)

    internal suspend fun emit(event: dynamic) {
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

    private suspend fun accept(
        text: String, images: dynamic, source: String, delivery: String?, expand: Boolean = true
    ): Message? {
        check(!disposed) { "Session has been disposed" }
        val result = if (_extensionRunner?.emitInput == null) null else
            resolve(_extensionRunner.emitInput(text, images, source, delivery ?: undefined))
        if (result?.action == "handled") return null
        val parts = result?.images ?: images
        val transformed = result?.text as? String ?: text
        val prompt = if (expand) resources.expand(transformed) else transformed
        return Message.user(prompt, List(parts?.length as? Int ?: 0) { asObject(parts[it]) })
    }

    private suspend fun enqueue(text: String, images: dynamic, source: String, delivery: String): String {
        if (command(text) != null) {
            error("Extension command \"${text.substringBefore(' ')}\" cannot be queued. Use prompt() or execute the command when not streaming.")
        }
        val input = preflights.prepare { accept(text, images, source, delivery) } ?: return "handled"
        return queue(input, delivery)
    }

    private suspend fun queue(input: Message, delivery: String?): String {
        check(delivery == "steer" || delivery == "followUp") { CONCURRENT }
        val message = preflights.prepare { normalizeImages(input) } ?: return "handled"
        if (delivery == "steer") session.steer(message) else session.followUp(message)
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
            emittingSettlement -> afterSettlement.add { resolve(sendCustomMessage(extra, options)) }
            options?.deliverAs == "nextTurn" -> nextTurn.add(message)
            session.isBeforeSettle -> session.deferCustomMessage(message)
            session.isBusy || preparing -> if (options?.deliverAs == "followUp") session.followUp(message) else session.steer(message)
            options?.triggerTurn == true -> startRun(message, json(
                "messageType" to "custom", "message" to asJs(message.fields)
            ))
            else -> {
                session.appendCustomMessage(message)
                agent.state.messages = agent.values.exports(session.state.messages)
            }
        }
        undefined
    }

    val isBashRunning get() = bash?.isBashRunning == true
    val hasPendingBashMessages get() = deferredBash.isNotEmpty()
    fun abortBash() { if (bash != null) bash.abortBash() }
    fun executeBash(command: String, onChunk: dynamic = undefined, options: dynamic = undefined): Promise<dynamic> {
        check(!disposed && bash != null) { "This session has no trusted Bash host" }
        return bash.executeBash(command, onChunk, options)
    }

    fun recordBashResult(command: String, result: dynamic, options: dynamic = undefined) {
        check(!disposed) { "Session has been disposed" }
        deferredBash.add(agent.values.message(json(
            "role" to "bashExecution", "command" to command, "timestamp" to nowMs().toDouble(),
            "output" to result.output, "exitCode" to result.exitCode, "cancelled" to result.cancelled,
            "truncated" to result.truncated, "fullOutputPath" to result.fullOutputPath,
            "fullOutputError" to result.fullOutputError, "excludeFromContext" to options?.excludeFromContext
        )))
        flushBash()
    }

    private fun flushBash() {
        if (session.isBusy || deferredBash.isEmpty()) return
        while (deferredBash.isNotEmpty()) {
            session.appendBashResult(deferredBash.first())
            deferredBash.removeFirst()
        }
        agent.state.messages = agent.values.exports(session.state.messages)
    }

    fun sendUserMessage(content: dynamic, options: dynamic = undefined): Promise<dynamic> {
        val parts = if (content is String) emptyList() else content.unsafeCast<Array<dynamic>>().toList()
        val text = content as? String ?: parts.filter { it.type == "text" }.joinToString("\n") { it.text as String }
        val images = parts.filter { it.type == "image" }
        return prompt(text, json(
            "source" to "extension", "expandPromptTemplates" to (options?.expandPromptTemplates == true),
            "images" to (if (images.isEmpty()) undefined else images.toTypedArray()),
            "streamingBehavior" to options?.deliverAs
        ))
    }

    private suspend fun runPrompt(inputs: List<Message>) {
        try {
            flushBash()
            agent.managed { signal ->
                if (abortRequested) agent.abort()
                session.prompt(inputs, signal)
            }
        } finally {
            flushBash()
        }
        preparing = false
        promptOptions = undefined
        val event = json("type" to "agent_settled", "aborted" to abortRequested)
        emittingSettlement = true
        try {
            resolve(_emitExtensionEvent(event))
            emit(event)
        } finally {
            emittingSettlement = false
        }
        while (afterSettlement.isNotEmpty()) afterSettlement.removeFirst()()
    }

    fun prompt(text: String, params: dynamic = undefined): Promise<dynamic> = startPromise {
        resolve(promptWithResult(text, params))
        undefined
    }

    fun promptWithResult(text: String, params: dynamic = undefined): Promise<String> = startPromise {
        if (emittingSettlement) {
            afterSettlement.add { resolve(prompt(text, params)) }
            return@startPromise "queued"
        }
        val delivery = params?.streamingBehavior as? String
        val source = params?.source as? String ?: "interactive"
        val images = params?.images
        val preflight = params?.preflightResult
        check(!disposed) { "Session has been disposed" }
        val action = if (params?.expandPromptTemplates != false) command(text) else null
        if (action != null) {
            try {
                resolve(action.handler(text.substringAfter(' ', "").trim(), _extensionRunner.createContext()))
            } catch (failure: dynamic) {
                if (_extensionRunner.emitError == null) throw failure
                _extensionRunner.emitError(json("event" to "command", "error" to failure.message))
            }
            if (preflight != null) preflight("handled")
            return@startPromise "handled"
        }
        check(!manualCompaction && navigation == null) {
            "Cannot submit a prompt while compaction is in progress. Wait for compaction to finish and retry."
        }
        val input = preflights.prepare {
            val message = accept(text, images, source, if (preparing || session.isBusy) delivery else null,
                params?.expandPromptTemplates != false)
            if (message != null && !preparing && !session.isBusy) selection.checkPromptAuth()
            message
        }
        if (input == null) {
            if (preflight != null) preflight("handled")
            return@startPromise "handled"
        }
        if (preparing || session.isBusy) {
            val outcome = queue(input, delivery)
            if (preflight != null) preflight(outcome)
            return@startPromise outcome
        }
        val actualImages = input.fields.objects("content").filter { it.string("type") == "image" }
        startRun(input, json("messageType" to "user", "prompt" to input.text,
            "images" to (if (actualImages.isEmpty()) undefined else actualImages.map(::asJs).toTypedArray())), preflight)
    }

    private fun imageOptions(): dynamic = json(
        "autoResizeImages" to (if (settingsManager?.getImageAutoResize == null) true else settingsManager.getImageAutoResize()),
        "resizeOptions" to (model?.inputLimits?.images?.resize ?: undefined)
    )

    private suspend fun normalizeImages(message: Message): Message {
        if (options.processImage == null || message.role != "user") return message
        val images = message.fields.objects("content").filter { it.string("type") == "image" }
        if (images.isEmpty()) return message
        val hints = mutableListOf<String>()
        val normalized = images.mapNotNull { part ->
            val binary = js("atob")(part.string("data")) as String
            val bytes = js("Uint8Array").from(ByteArray(binary.length) { binary[it].code.toByte() })
            val result = resolve(options.processImage(bytes, part.string("mimeType"), imageOptions()))
            if (result.ok != true) {
                hints.add(result.message)
                null
            } else {
                if (result.hints != null) hints.addAll(result.hints.unsafeCast<Array<String>>())
                asObject(json("type" to "image", "data" to result.data, "mimeType" to result.mimeType))
            }
        }
        return Message.user((listOf(message.text) + hints).joinToString("\n"), normalized)
    }

    internal suspend fun normalizeToolResult(result: dynamic): dynamic {
        if (options.normalizeToolResultImages == null || result?.content == null) return result
        val parts = result.content.unsafeCast<Array<dynamic>>()
        if (parts.none { it.type == "image" }) return result
        val normalized = resolve(options.normalizeToolResultImages(parts, imageOptions()))
        return js("Object").assign(json(), result, json("content" to normalized))
    }

    private suspend fun startRun(input: Message, trigger: dynamic, preflight: dynamic = undefined): String {
        val previousIdle = runIdle
        val completion = CompletableDeferred<Unit>()
        runIdle = completion
        preparing = true
        abortRequested = false
        try {
            val inputs = preflights.prepare { prepareRun(input, trigger) }
            if (inputs == null) {
                // Admission already reserved a run. Settle it as aborted without committing unfinished input.
                if (abortRequested && !disposed) runPrompt(emptyList())
                if (preflight != null) preflight("handled")
                return "handled"
            }
            check(!disposed && sessionManager.current() === session.manager) { "Session was replaced" }
            session.setCompactionPolicy(compactionPolicy())
            if (preflight != null) preflight("started")
            nextTurn.clear()
            runPrompt(inputs)
            return "started"
        } finally {
            preparing = false
            promptOptions = undefined
            runIdle = previousIdle
            completion.complete(Unit)
        }
    }

    private suspend fun prepareRun(input: Message, trigger: dynamic): List<Message> {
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
        return listOf(normalizeImages(input)) + nextTurn + List(added?.length as? Int ?: 0) { custom(added[it]) }
    }

    fun abort(): Promise<dynamic> = startPromise {
        abortRequested = true
        preflights.cancel()
        afterSettlement.clear()
        abortBash()
        session.abort()
        agent.abort()
        resolve(waitForIdle())
        undefined
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        preflights.cancel()
        afterSettlement.clear()
        abortBash()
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
