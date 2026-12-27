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
    internal var extensionModels: JsModelRuntime? = null
    private var registeredSelection: Pair<String, String>? = null
    private var registeredModel: dynamic = null
    internal val extensionTransport: dynamic = options.streamFn
    internal val defaultStream: dynamic = options.defaultStreamFn
    val modelRuntime: dynamic get() = options.modelRuntime ?: extensionModels ?: undefined
    val cwd: String = options.cwd as? String ?: sessionManager.getCwd()
    val model: dynamic get() = agent.state.model
    internal val routing = JsSessionRouting(this)
    val routedModel: dynamic get() = routing.routedModel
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
    internal val registrationErrors = (options.registrationErrors as? Array<dynamic>)?.toMutableList()
        ?: mutableListOf<dynamic>()
    val extensionsResult: dynamic get() {
        if (loaded == null || registrationErrors.isEmpty()) return loaded ?: undefined
        val errors = js("Array").from(loaded.errors ?: js("[]"))
        for (entry in registrationErrors) errors.push(json("path" to entry.extensionPath, "error" to entry.error))
        return js("Object").assign(json(), loaded, json("errors" to errors))
    }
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
    private var reloading = false
    private var reloadIdle: CompletableDeferred<Unit>? = null
    // A failed reload retires the live runner before the replacement is installed.
    private var extensionsRetired = false
    private val extensionBindings: dynamic = json()
    private var extensionsBound = false
    private var unsubscribeExtensionError: dynamic = undefined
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
    internal val session: AgentSession
    private val selection: JsModelSelection
    internal val calls: JsSessionToolRunner
    val extensionRunner: dynamic get() = _extensionRunner
    private val releaseAgent: () -> Unit
    private val releaseRetry: () -> Unit
    private val releaseCompaction: () -> Unit
    private val provider = if (options.configureProvider == true) JsSessionProvider(this, options) else null
    private val configuredStream: dynamic = if (provider == null) null else provider::stream

    internal fun runtimeResolvesAuth(stream: dynamic, selected: dynamic): Boolean {
        if (configuredStream == null || stream !== configuredStream || options.customStream == true) return false
        if (options.modelRuntime != null) return options.modelRuntime.streamSimple != null && options.streamFn != null
        return extensionModels?.getPhysicalModel(selected.provider, selected.id) != null
    }

    init {
        if (configuredStream != null) agent.options.streamFunction = configuredStream
        // Tools may query extension settings while their initial loadout is prepared.
        val extensions = if (_extensionRunner == null && loaded != null) {
            JsSessionExtensions(this, loaded, options.localModels as? JsModelRuntime)
        } else null
        if (extensions != null) _extensionRunner = extensions.runner()
        if (options.extensionRunnerRef != null) options.extensionRunnerRef.current = _extensionRunner
        routing.bind()
        val config = agent.sessionConfig()
        calls = JsSessionToolRunner(this, tools, config) { event ->
            resolve(_emitExtensionEvent(event))
            emit(event)
        }
        agent.state.tools = calls.bind(tools.refresh(initial = true))
        session = AgentSession(
            sessionManager.current(), config.copy(hooks = calls.hooks(), stream = ModelStream { request, emit ->
                agent.sessionConfig().stream.stream(request, emit)
            }, prepareRequest = { context, model, level, signal ->
                agent.sessionConfig().prepareRequest(context, model, level, signal)
            }, transformContext = { messages, signal ->
                hideToolDeclarations(config.transformContext(messages, signal), tools.hidden)
            }, prepareToolResult = { message ->
                calls.withNestedCalls(config.prepareToolResult(message))
            }, finalizeMessage = { original ->
                val message = config.finalizeMessage(original)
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
            hooks = sessionHooks(),
            lookupModel = { provider, id ->
                val found = if (modelRuntime?.getModel != null) modelRuntime.getModel(provider, id) else null
                if (found == null) null else agent.values.model(found)
            },
            projectBranch = { cc.unitmesh.autodev.coding.compaction.readProjection(sessionManager.buildSessionProjection()) }
        )
        selection = JsModelSelection(options, session, { extensionModels }, ::levelChanged) { event ->
            rememberRegistration()
            livePrompt = undefined
            resolve(_emitExtensionEvent(event))
        }
        extensions?.bindProviders()
        rememberRegistration()
        bash = if (options.createSessionBash == null || tools.definition("bash") == null) null else options.createSessionBash(
            cwd, { event: dynamic -> startPromise { emit(event) } }, ::recordBashResult
        )
        agent.state.messages = agent.values.exports(session.state.messages)
        releaseAgent = session.subscribe { event, _ ->
            val raw = agent.values.event(event)
            if (event is AgentEvent.MessageEnd) routing.remember(event.message)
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
            routing.onRetry(event)
            val raw = retryEvent(event)
            if (event is RetryEvent.Finished) agent.state.messages = agent.values.exports(session.state.messages)
            if (raw != null) emit(raw)
            // The start event observes the failed attempt. The wait observes the edited branch.
            if (event is RetryEvent.Scheduled) agent.state.messages = agent.values.exports(session.state.messages)
        }
        releaseCompaction = session.subscribeCompaction {
            routing.onCompaction(it)
            compacting = it is CompactionEvent.Start
            agent.state.messages = agent.values.exports(session.state.messages)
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
            "cwd" to cwd, "model" to promptModel(model), "selectedTools" to getActiveToolNames(),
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
            if (event.type == "session_start" && runner.reportUnhandledMcpServers != null) {
                runner.reportUnhandledMcpServers()
            }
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
    val cacheWarmingStatus: dynamic get() = provider?.cacheStatus ?: undefined
    fun getSystemPromptOptions(): dynamic {
        val options: dynamic = if (promptOptions != null) promptOptions else {
            if (livePrompt == null) livePrompt = baseOptions()
            livePrompt
        }
        options.model = promptModel(model)
        return options
    }
    internal fun renderPrompt(input: dynamic) = jsBuildSystemPrompt(input, presentation)
    fun getActiveToolNames(): Array<String> = tools.active.toTypedArray()
    fun getCallableToolNames(): Array<String> = tools.callable.toTypedArray()
    fun getAllTools(): Array<dynamic> = tools.info()
    fun getToolDefinition(name: String): dynamic = tools.definition(name)
    val sessionName: dynamic get() = sessionManager.getSessionName()
    fun setSessionName(name: String) {
        checkSessionOpen()
        sessionManager.appendSessionInfo(name)
        val event = json("type" to "session_info_changed", "name" to sessionName)
        notifyChange(event)
    }

    // Synchronous setters can outlive their runner. A retired generation must neither
    // reject an unobserved promise nor deliver its notifications to a replacement.
    private fun notifyChange(event: dynamic, extensionEvent: dynamic = event) {
        val runner = _extensionRunner
        fun current() = !disposed && !extensionsRetired && _extensionRunner === runner
        startPromise {
            try {
                emit(event)
                if (current() && runner != null) resolve(_emitExtensionEvent(extensionEvent))
            } catch (failure: dynamic) {
                if (current()) reportExtensionError(extensionErrorMessage(failure))
            }
        }
    }

    private fun install(update: () -> Array<dynamic>) {
        check(!disposed && (!session.isBusy || isStreaming)) {
            "Cannot change tools during session maintenance"
        }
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

    private fun rememberRegistration() {
        val active = model
        if (active == null || modelRuntime?.getModel == null) {
            registeredSelection = null
            registeredModel = null
            return
        }
        registeredModel = modelRuntime.getModel(active.provider, active.id)
        registeredSelection = if (registeredModel != null) Pair(active.provider as String, active.id as String) else null
    }

    // An explicit host model can coexist with a partial or empty extension catalog.
    // Only a previously registered selection can be retired by a catalog change.
    internal fun refreshRegisteredModel(checkOnly: Boolean = false) {
        val active = model ?: return
        val key = Pair(active.provider as String, active.id as String)
        val runtime = modelRuntime
        val refreshed = if (runtime?.getModel == null) null else runtime.getModel(active.provider, active.id)
        if (refreshed != null) {
            // External registries can allocate a new copy on every lookup. Preserve the live host object.
            if (checkOnly && (runtime !is JsModelRuntime || registeredModel === refreshed)) return
            registeredModel = refreshed
            registeredSelection = key
            if (refreshed === active) return
            session.refreshModel(agent.values.model(refreshed))
            agent.state.model = refreshed
            livePrompt = undefined
            return
        }
        if (registeredSelection != key) return
        val snapshot: Array<dynamic>? = when {
            runtime?.getAvailableSnapshot != null -> runtime.getAvailableSnapshot()
            runtime?.getModels != null -> runtime.getModels()
            else -> null
        }
        val next = snapshot?.firstOrNull()
        if (next != null) {
            session.setModel(agent.values.model(next))
            agent.state.model = next
        } else agent.state.model = undefined
        rememberRegistration()
        livePrompt = undefined
    }

    fun setModel(next: dynamic, options: dynamic = undefined): Promise<dynamic> = startPromise {
        checkSessionOpen()
        selection.setModel(next, options)
        undefined
    }

    fun cycleModel(direction: String = "forward"): Promise<dynamic> = startPromise {
        checkSessionOpen()
        selection.cycleModel(direction)
    }
    private fun levelChanged(previous: String, level: String) {
        notifyChange(
            json("type" to "thinking_level_changed", "level" to level),
            json("type" to "thinking_level_select", "level" to level, "previousLevel" to previous),
        )
    }
    fun setScopedModels(models: dynamic) = selection.setScopedModels(models)
    val scopedModels: Array<dynamic> get() = selection.scopedModels
    fun getAvailableThinkingLevels(): Array<String> = selection.getAvailableThinkingLevels()
    fun setThinkingLevel(level: String, options: dynamic = undefined) = selection.setThinkingLevel(level, options)
    fun cycleThinkingLevel(): dynamic = selection.cycleThinkingLevel()

    fun setSteeringMode(mode: String) { agent.steeringMode = mode }
    fun setFollowUpMode(mode: String) { agent.followUpMode = mode }
    fun abortRetry() { if (isRetrying) session.abort() }
    fun bindExtensions(bindings: dynamic = undefined): Promise<dynamic> = startPromise {
        checkSessionOpen()
        if (bindings != null) for (key in listOf("commandContextActions", "uiContext", "mode", "onError")) {
            if (bindings[key] !== undefined) extensionBindings[key] = bindings[key]
        }
        extensionsBound = true
        applyBindings()
        resolve(_emitExtensionEvent(options.sessionStartEvent ?: json("type" to "session_start", "reason" to "startup")))
        undefined
    }

    private fun releaseExtensionErrorListener() {
        if (jsTypeOf(unsubscribeExtensionError) == "function") unsubscribeExtensionError()
        unsubscribeExtensionError = undefined
    }

    private fun applyBindings() {
        if (extensionBindings.commandContextActions != null && _extensionRunner?.setCommandActions != null) {
            _extensionRunner.setCommandActions(extensionBindings.commandContextActions)
        }
        if (_extensionRunner?.setUIContext != null) {
            _extensionRunner.setUIContext(extensionBindings.uiContext, extensionBindings.mode)
        }
        releaseExtensionErrorListener()
        if (extensionBindings.onError != null && _extensionRunner?.onError != null) {
            unsubscribeExtensionError = _extensionRunner.onError(extensionBindings.onError)
        }
    }

    private fun checkSessionOpen() {
        check(!disposed) { "Session has been disposed" }
        check(!reloading) { "Wait for the current reload to finish before using the session." }
    }

    private fun pendingExtensions(): dynamic = try {
        if (loader?.getExtensions != null) loader.getExtensions() else null
    } catch (_: Throwable) {
        null
    }

    private fun releaseFreshRuntime(fresh: dynamic, previousRuntime: dynamic) {
        if (options.extensionRunner != null) return
        val runtime = fresh?.runtime
        if (runtime !== previousRuntime && runtime?.invalidate != null) {
            runtime.invalidate()
        }
    }

    fun reload(reloadOptions: dynamic = undefined): Promise<dynamic> = startPromise {
        check(!disposed) { "Session has been disposed" }
        check(!isCompacting) { "Wait for compaction to finish before reloading." }
        check(!reloading) { "Wait for the current reload to finish before reloading." }
        check(isIdle) { "Wait for the current response to finish before reloading." }
        // Claim exclusive reload before the first suspension so a second caller cannot pass isIdle.
        val completion = CompletableDeferred<Unit>()
        reloading = true
        reloadIdle = completion
        var installed = false
        var releasedPending = false
        var fresh: dynamic = null
        val previousLoaded = loaded
        val previousRunner = _extensionRunner
        val previousRuntime = previousLoaded?.runtime
        val previousErrors = registrationErrors.toList()
        val previousDefaults = tools.defaults()
        try {
            // A previous failed reload already shut down and retired this generation.
            if (!extensionsRetired) {
                resolve(_emitExtensionEvent(json("type" to "session_shutdown", "reason" to "reload")))
                if (options.extensionRunner == null) {
                    releaseExtensionErrorListener()
                    extensionsRetired = true
                    if (_extensionRunner?.invalidate != null) _extensionRunner.invalidate()
                }
            }
            if (settingsManager?.reload != null) resolve(settingsManager.reload())
            if (loader?.reload != null) resolve(loader.reload())
            fresh = if (loader?.getExtensions != null) loader.getExtensions() else null
            if (disposed) {
                releaseFreshRuntime(fresh, previousRuntime)
                releasedPending = true
                error("Session has been disposed")
            }
            if (options.extensionRunner == null) {
                loaded = fresh
                registrationErrors.clear()
                tools.replaceExtensions(fresh)
                val extensions = if (fresh == null) null else JsSessionExtensions(this@JsAgentSession, fresh)
                _extensionRunner = extensions?.runner() ?: undefined
                if (options.extensionRunnerRef != null) options.extensionRunnerRef.current = _extensionRunner
                applyBindings()
                extensions?.bindProviders()
                refreshRegisteredModel()
            }
            installed = true
            extensionsRetired = false
            install { tools.reload(previousDefaults) }
            val event = json("type" to "session_start", "reason" to "reload")
            if (extensionsBound) {
                if (reloadOptions?.beforeSessionStart != null) resolve(reloadOptions.beforeSessionStart())
                check(!disposed) { "Session has been disposed" }
                resolve(_emitExtensionEvent(event))
            }
            undefined
        } finally {
            // Failure or dispose must drop a loaded runtime without reviving the retired one.
            if (!installed) {
                if (!releasedPending) {
                    if (fresh == null) fresh = pendingExtensions()
                    releaseFreshRuntime(fresh, previousRuntime)
                }
                if (options.extensionRunner == null && (loaded !== previousLoaded || _extensionRunner !== previousRunner)) {
                    try {
                        if (_extensionRunner?.invalidate != null) _extensionRunner.invalidate()
                    } catch (_: dynamic) {
                    }
                    loaded = previousLoaded
                    registrationErrors.clear()
                    registrationErrors.addAll(previousErrors)
                    tools.replaceExtensions(previousLoaded)
                    _extensionRunner = previousRunner
                    if (options.extensionRunnerRef != null) options.extensionRunnerRef.current = _extensionRunner
                }
            }
            reloading = false
            if (reloadIdle === completion) reloadIdle = null
            completion.complete(Unit)
        }
    }
    fun getSteeringMessages() = session.steeringMessages().filter { it.role == "user" }.map { it.text }.toTypedArray()
    fun getFollowUpMessages() = session.followUpMessages().filter { it.role == "user" }.map { it.text }.toTypedArray()
    fun getContextUsage(): dynamic = jsGetContextUsage(sessionManager, routing.limitsWindow)
    fun getSessionStats(): dynamic = jsGetSessionStats(sessionManager, routing.limitsWindow)
    fun getLastAssistantText(): dynamic = session.getLastAssistantText() ?: undefined
    val isCompacting get() = navigation != null || manualCompaction || compacting
    val isIdle get() = !isCompacting && !reloading && !session.isBusy && !preparing && !preflights.busy
    fun waitForIdle(): Promise<dynamic> = startPromise {
        preflights.await()
        if (!emittingSettlement) runIdle?.await()
        reloadIdle?.await()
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
                navigate(session, targetId, params) {
                    navigation = null
                    install { tools.restoreBranch() }
                }
            } finally {
                if (navigation === owner) navigation = null
            }
        }
    }
    private fun rejectBusy(message: String): Promise<dynamic> = Promise.reject(js("new Error(message)"))
    fun abortBranchSummary() { if (navigation != null) { session.abort(); agent.abort() } }

    internal fun compactionSettings(): dynamic =
        if (settingsManager?.getCompactionSettings == null) options.compaction
        else settingsManager.getCompactionSettings(model)

    private fun compactionPolicy(manual: Boolean = false): CompactionPolicy? {
        val config = compactionSettings()
        if (!manual && config == null) return null
        return CompactionPolicy(
            summaryStream(options.defaultStreamFn), settings(config), routing.limitsWindow
        ) { preparation, reason, _, instructions, retry -> beforeCompact(preparation, reason, instructions, retry) }
    }

    fun compact(instructions: String? = null): Promise<dynamic> = startPromise {
        if (preparing || isStreaming) resolve(abort())
        check(isIdle) { "Cannot compact while the session is busy." }
        refreshRegisteredModel(checkOnly = true)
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
        checkSessionOpen()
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
        checkSessionOpen()
        enqueue(text, images, options?.source as? String ?: "interactive", "steer")
    }

    fun followUp(text: String, images: dynamic = undefined, options: dynamic = undefined): Promise<String> = startPromise {
        checkSessionOpen()
        enqueue(text, images, options?.source as? String ?: "interactive", "followUp")
    }

    private fun custom(extra: dynamic) = agent.values.message(json(
        "role" to "custom", "customType" to extra.customType, "content" to (extra.content ?: js("[]")),
        "display" to extra.display, "details" to extra.details, "timestamp" to nowMs().toDouble()
    ))

    fun sendCustomMessage(extra: dynamic, options: dynamic = undefined): Promise<dynamic> = startPromise {
        checkSessionOpen()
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
                val appended = agent.values.export(message)
                emit(json("type" to "message_start", "message" to appended))
                emit(json("type" to "message_end", "message" to appended))
            }
        }
        undefined
    }

    val isBashRunning get() = bash?.isBashRunning == true
    val hasPendingBashMessages get() = deferredBash.isNotEmpty()
    fun abortBash() { if (bash != null) bash.abortBash() }
    fun executeBash(command: String, onChunk: dynamic = undefined, options: dynamic = undefined): Promise<dynamic> {
        checkSessionOpen()
        check(bash != null) { "This session has no trusted Bash host" }
        return bash.executeBash(command, onChunk, options)
    }

    fun recordBashResult(command: String, result: dynamic, options: dynamic = undefined) {
        checkSessionOpen()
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
        provider?.onAgentSettled()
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
        checkSessionOpen()
        refreshRegisteredModel(checkOnly = true)
        val action = if (params?.expandPromptTemplates != false) command(text) else null
        if (action != null) {
            val runner = _extensionRunner
            val context = if (runner.createCommandContext != null) runner.createCommandContext() else runner.createContext()
            try {
                resolve(action.handler(text.substringAfter(' ', ""), context))
            } catch (failure: dynamic) {
                if (runner.emitError == null) throw failure
                runner.emitError(json(
                    "extensionPath" to "command:${text.drop(1).substringBefore(' ')}",
                    "event" to "command", "error" to extensionErrorMessage(failure)
                ))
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
        "resizeOptions" to (routing.limitsModel?.inputLimits?.images?.resize ?: undefined)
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
        routing.beginRun()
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
        else install { tools.prepare() }
        tools.clearPending()
        promptOptions.selectedTools = getActiveToolNames()
        promptOptions.hiddenTools = tools.hidden.toTypedArray()
        promptOptions.model = promptModel(model)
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
        extensionsRetired = true
        releaseExtensionErrorListener()
        if (_extensionRunner?.invalidate != null) _extensionRunner.invalidate()
        // An in-flight reload observes disposed and releases any pending runtime in its own finally.
        provider?.close()
        routing.close()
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
    }
}
