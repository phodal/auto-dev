@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.compaction.CompactionResult
import cc.unitmesh.autodev.coding.compaction.modelSummarizer
import cc.unitmesh.autodev.coding.compaction.settings
import cc.unitmesh.autodev.coding.prompt.jsBuildSystemPromptSections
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
    var _extensionRunner: dynamic = options.extensionRunner
    private var promptOptions: dynamic = undefined
    private val listeners = mutableSetOf<dynamic>()
    private var disposed = false
    private var preparing = false
    private val session: AgentSession
    private val releaseAgent: () -> Unit
    private val releaseRetry: () -> Unit
    private val releaseCompaction: () -> Unit

    init {
        if (_extensionRunner == null && loader?.getExtensions != null) {
            _extensionRunner = JsSessionExtensions(this, loader.getExtensions()).runner()
        }
        if (options.baseToolsOverride != null) agent.state.tools = js("Object").values(options.baseToolsOverride)
        val config = agent.sessionConfig()
        val hooks = config.hooks.copy(before = { input ->
            val decision = config.hooks.before(input)
            if (decision?.block == true || (_extensionRunner?.hasHandlers != null && _extensionRunner.hasHandlers("tool_call") == false)) decision
            else if (_extensionRunner?.emitToolCall == null) decision
            else {
                val arguments = asJs(decision?.arguments ?: input.arguments)
                val response = resolve(_extensionRunner.emitToolCall(json(
                    "type" to "tool_call", "toolName" to input.call.name,
                    "toolCallId" to input.call.id, "input" to arguments
                )))
                BeforeTool(response?.block == true, response?.reason as? String, response?.terminate == true, asObject(arguments))
            }
        })
        session = AgentSession(
            sessionManager.current(), config.copy(hooks = hooks), agent.values.tools(agent.state.tools),
            systemSections = { asObject(jsBuildSystemPromptSections(promptOptions ?: baseOptions())) },
            retryPolicy = if (settingsManager == null) null else retryPolicy(settingsManager.getRetrySettings()),
            compaction = compactionPolicy(),
            existingAgent = agent.core
        )
        agent.state.messages = agent.values.exports(session.state.messages)
        releaseAgent = session.subscribe { event, _ ->
            val raw = agent.values.event(event)
            resolve(_emitExtensionEvent(raw))
            emit(raw)
            if (event is AgentEvent.MessageEnd && event.message.role == "user") queueChanged()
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
        for (tool in agent.state.tools.unsafeCast<Array<dynamic>>()) {
            if (tool.promptSnippet != null) snippets[tool.name] = tool.promptSnippet
            if (tool.promptGuidelines != null) guidelines[tool.name] = tool.promptGuidelines
        }
        return json(
            "cwd" to cwd, "model" to model, "selectedTools" to getActiveToolNames(),
            "toolSnippets" to snippets, "toolGuidelines" to guidelines,
            "customPrompt" to loader?.getSystemPrompt(),
            "appendSystemPrompt" to loader?.getAppendSystemPrompt()?.join("\n\n"),
            "contextFiles" to loader?.getAgentsFiles()?.agentsFiles, "skills" to loader?.getSkills()?.skills
        )
    }

    fun _emitExtensionEvent(event: dynamic): Promise<dynamic> = startPromise {
        val runner = _extensionRunner
        if (runner != null) {
            if (event.type == "message_end" && runner.emitMessageEnd != null) resolve(runner.emitMessageEnd(event))
            else if (runner.emit != null) resolve(runner.emit(event))
        }
        undefined
    }

    val isStreaming get() = agent.state.isStreaming
    val isRetrying get() = session.isRetrying
    val retryAttempt get() = session.retryAttempt
    val pendingMessageCount get() = getSteeringMessages().size + getFollowUpMessages().size
    val messages: dynamic get() = agent.state.messages
    val systemPrompt get() = agent.state.systemPrompt
    fun getActiveToolNames(): Array<String> = agent.state.tools.unsafeCast<Array<dynamic>>().map { it.name as String }.toTypedArray()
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

    private suspend fun queueChanged() = emit(json(
        "type" to "queue_update", "steering" to getSteeringMessages(), "followUp" to getFollowUpMessages()
    ))

    private suspend fun accept(text: String, images: dynamic, source: String, delivery: String?): Message? {
        check(!disposed) { "Session has been disposed" }
        val result = if (_extensionRunner?.emitInput == null) null else
            resolve(_extensionRunner.emitInput(text, images, source, delivery ?: undefined))
        if (result?.action == "handled") return null
        val parts = result?.images ?: images
        return Message.user(result?.text as? String ?: text, List(parts?.length as? Int ?: 0) { asObject(parts[it]) })
    }

    private suspend fun enqueue(text: String, images: dynamic, source: String, delivery: String): String {
        val input = accept(text, images, source, delivery) ?: return "handled"
        if (delivery == "steer") session.steer(input) else session.followUp(input)
        queueChanged()
        return "queued"
    }

    fun steer(text: String, images: dynamic = undefined): Promise<String> = startPromise {
        enqueue(text, images, "interactive", "steer")
    }

    fun followUp(text: String, images: dynamic = undefined): Promise<String> = startPromise {
        enqueue(text, images, "interactive", "followUp")
    }

    fun prompt(text: String, params: dynamic = undefined): Promise<String> = startPromise {
        val delivery = params?.streamingBehavior as? String
        val source = params?.source as? String ?: "interactive"
        val images = params?.images
        val preflight = params?.preflightResult
        if (preparing || session.isBusy) {
            check(delivery == "steer" || delivery == "followUp") { CONCURRENT }
            val outcome = enqueue(text, images, source, checkNotNull(delivery))
            if (preflight != null) preflight(outcome)
            return@startPromise outcome
        }
        preparing = true
        try {
            val input = accept(text, images, source, delivery)
            if (input == null) {
                if (preflight != null) preflight("handled")
                return@startPromise "handled"
            }
            val trigger = json("messageType" to "user", "prompt" to input.text, "images" to images)
            promptOptions = baseOptions()
            val response = if (_extensionRunner?.emitBeforeAgentStart == null) null else
                resolve(_extensionRunner.emitBeforeAgentStart(trigger, promptOptions))
            if (response?.systemPromptOptions != null) promptOptions = response.systemPromptOptions
            val added = response?.messages
            val inputs = listOf(input) + List(added?.length as? Int ?: 0) { index ->
                val extra = added[index]
                agent.values.message(json("role" to "custom", "customType" to extra.customType,
                    "content" to (extra.content ?: js("[]")), "display" to extra.display,
                    "details" to extra.details, "timestamp" to nowMs().toDouble()))
            }
            check(!disposed && sessionManager.current() === session.manager) { "Session was replaced" }
            session.setCompactionPolicy(compactionPolicy())
            if (preflight != null) preflight("started")
            agent.managed { signal -> session.prompt(inputs, signal) }
            "started"
        } finally {
            preparing = false
            promptOptions = undefined
        }
    }

    fun abort(): Promise<dynamic> = startPromise {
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
        if (_extensionRunner?.invalidate != null) _extensionRunner.invalidate()
    }
}
