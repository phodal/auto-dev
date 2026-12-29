@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.await
import kotlin.js.Promise
import kotlin.js.json

private fun copySet(values: dynamic): dynamic = js("new Set(values)")
private fun modeName(mode: QueueMode) = if (mode == QueueMode.ALL) "all" else "one-at-a-time"
private fun listenerError(reason: dynamic): Nothing {
    if (reason is Throwable) throw reason
    throw IllegalStateException(js("String")(reason) as String)
}

private fun defaultModel() = json(
    "id" to "unknown", "name" to "unknown", "api" to "unknown", "provider" to "unknown",
    "baseUrl" to "", "reasoning" to false, "input" to emptyArray<String>(),
    "cost" to json("input" to 0, "output" to 0, "cacheRead" to 0, "cacheWrite" to 0),
    "contextWindow" to 0, "maxTokens" to 0
)

private val defaultConvert: (Array<dynamic>) -> Array<dynamic> = { messages ->
    messages.filter {
        when (it.role) {
            "system", "user", "assistant", "toolResult" -> true
            else -> false
        }
    }.toTypedArray()
}

private val loopOptions = arrayOf(
    "sessionId", "onPayload", "onResponse", "onProviderStreamEvent", "transport", "thinkingBudgets",
    "maxRetryDelayMs", "identity", "toolExecution", "beforeToolCall", "afterToolCall", "missingToolError",
    "finishTurn", "prepareRequest", "transformContext", "getApiKey"
)

private class JsRun(val managed: Boolean) {
    var started = false
    val controller: dynamic = js("new AbortController()")
    private lateinit var complete: (dynamic) -> Unit
    val idle = Promise<dynamic> { resolve, _ -> complete = resolve }
    fun finish() = complete(undefined)
}

// The SDK consumes this shape directly. There is no separate JavaScript class or prototype.
external class JsAgentState private constructor() {
    val systemPrompt: String
    var model: dynamic
    var thinkingLevel: String
    var tools: dynamic
    var messages: dynamic
    var isStreaming: Boolean
    var streamingMessage: dynamic
    var pendingToolCalls: dynamic
    var errorMessage: dynamic
}

// A plain object keeps only the public fields visible to spread, Object.assign and JSON.stringify.
private fun createState(core: Agent, values: JsValues, initial: dynamic): JsAgentState {
    val state = json().unsafeCast<JsAgentState>()
    var messages: dynamic = values.exports(core.state.messages)
    var tools: dynamic = initial?.tools?.slice() ?: js("[]")

    fun accessor(key: String, read: () -> dynamic, write: ((dynamic) -> Unit)? = null) {
        val descriptor: dynamic = json("enumerable" to true, "configurable" to true, "get" to read)
        if (write != null) descriptor.set = write
        js("Object").defineProperty(state, key, descriptor)
    }

    accessor("systemPrompt", {
        val system = messages.unsafeCast<Array<dynamic>>().filter { it.role == "system" }
        Transcript.systemPrompt(system.map { Message(asObject(it)) })
    })
    state.model = values.exportModel(core.state.model)
    state.thinkingLevel = core.state.thinkingLevel
    accessor("tools", { tools }) { tools = it.slice() }
    accessor("messages", { messages }) { messages = it.slice() }
    state.isStreaming = false
    state.streamingMessage = undefined
    state.pendingToolCalls = js("new Set()")
    state.errorMessage = undefined
    return state
}

@JsExport
class JsAgent(val options: dynamic) {
    private var active: JsRun? = null
    private var published: dynamic = undefined
    val signal: dynamic get() = active?.controller?.signal ?: undefined
    @JsExport.Ignore
    val values = JsValues { signal }
    private val initial: dynamic = options.initialState
    @JsExport.Ignore
    val core = Agent(
        values.config(
            options, values.model(initial?.model ?: defaultModel()), initial?.thinkingLevel as? String ?: "off",
            options.streamFunction, stateful = true
        ),
        values.messages(initial?.messages),
        values.tools(initial?.tools),
        initial?.systemPrompt as? String,
        queueMode(options.steeringMode),
        queueMode(options.followUpMode)
    )
    private val publicState = createState(core, values, initial)
    // External classes cannot be re-exported. The public facade declares AgentState in types.d.ts.
    @JsName("state")
    val exportedState: dynamic get() = state
    @JsExport.Ignore
    val state: JsAgentState get() {
        // A managed session can also be between attempts, for example during retry backoff.
        if (active?.managed == true) publicState.isStreaming = core.state.isStreaming
        return publicState
    }

    init {
        if (options.convertToLlm == null) options.convertToLlm = defaultConvert
        core.subscribe { event, _ ->
            published = undefined
            observe(event)
            // prompt() yields before the first steering poll, even without subscribers.
            if (event is AgentEvent.TurnStart && active?.managed == false) Promise.resolve<dynamic>(undefined).await()
        }
    }

    // Keep the same state object and distinct pending sets and frames across event deliveries.
    private fun observe(event: AgentEvent) {
        when (event) {
            is AgentEvent.AgentStart -> {
                active?.started = true
                state.isStreaming = true
                state.streamingMessage = undefined
                state.errorMessage = undefined
            }
            is AgentEvent.MessageStart -> state.streamingMessage = values.export(event.message)
            is AgentEvent.MessageUpdate -> state.streamingMessage = values.export(event.frame.partial)
            is AgentEvent.MessageEnd -> {
                state.streamingMessage = undefined
                state.messages.push(values.export(event.message))
            }
            is AgentEvent.ToolStart -> state.pendingToolCalls = copySet(state.pendingToolCalls).add(event.call.id)
            is AgentEvent.ToolEnd -> {
                val pending = copySet(state.pendingToolCalls)
                pending.delete(event.outcome.call.id)
                state.pendingToolCalls = pending
            }
            is AgentEvent.TurnEnd -> {
                val error = event.message.fields.string("errorMessage")
                if (event.message.role == "assistant" && !error.isNullOrEmpty()) state.errorMessage = error
            }
            is AgentEvent.AgentEnd -> state.streamingMessage = undefined
            else -> Unit
        }
    }

    private fun clearTransient() {
        state.isStreaming = false
        state.streamingMessage = undefined
        state.pendingToolCalls = js("new Set()")
    }

    var steeringMode: String
        get() = modeName(core.steeringMode)
        set(value) { core.steeringMode = queueMode(value) }
    var followUpMode: String
        get() = modeName(core.followUpMode)
        set(value) { core.followUpMode = queueMode(value) }

    fun subscribe(listener: dynamic): () -> Unit = core.subscribe(listener) { event, _ ->
        if (published == null) published = values.event(event)
        // The promise captures synchronous throws and preserves an original JS Error on rejection.
        Promise<dynamic> { resolve, _ -> resolve(listener(published, signal)) }.catch(::listenerError).await()
    }
    fun steer(message: dynamic) = core.steer(values.message(message))
    fun followUp(message: dynamic) = core.followUp(values.message(message))
    fun clearSteeringQueue() = core.clearSteeringQueue()
    fun clearFollowUpQueue() = core.clearFollowUpQueue()
    fun clearAllQueues() = core.clearAllQueues()
    fun hasQueuedMessages() = core.hasQueuedMessages()
    fun peekQueuedMessages(): dynamic = values.exports(core.peekQueuedMessages())
    fun waitForIdle(): Promise<dynamic> = active?.idle ?: Promise.resolve<dynamic>(undefined)

    fun reset() {
        check(active == null) { "Agent is already processing. Wait for completion before resetting." }
        core.replaceMessages(values.messages(state.messages))
        core.reset()
        state.messages = values.exports(core.state.messages)
        clearTransient()
        state.errorMessage = undefined
    }

    fun abort() {
        core.abort()
        active?.controller?.abort()
    }

    @JsExport.Ignore
    fun standaloneStream(params: dynamic, provider: dynamic): ModelStream = values.stream(params, provider, standalone = true)

    @JsExport.Ignore
    fun sessionConfig(managedSession: Boolean = true): LoopConfig {
        // Never forward constructor-only fields (especially unprojected history) to the provider.
        val snapshot: dynamic = json()
        for (field in loopOptions) snapshot[field] = options[field]
        if (options.convertToLlm !== defaultConvert) snapshot.convertToLlm = options.convertToLlm
        if (options.prepareNextTurnWithContext != null || options.prepareNextTurn != null) {
            snapshot.prepareNextTurnWithContext = { context: dynamic, signal: dynamic ->
                when {
                    options.prepareNextTurnWithContext != null -> options.prepareNextTurnWithContext(context, signal)
                    options.prepareNextTurn != null -> options.prepareNextTurn(signal)
                    else -> undefined
                }
            }
        }
        return values.config(snapshot, values.model(state.model), state.thinkingLevel, options.streamFunction, stateful = true, managedSession = managedSession)
    }

    @JsExport.Ignore
    suspend fun managed(block: suspend (AbortSignal) -> Unit) = withRun(true, block)

    private suspend fun withRun(managed: Boolean, block: suspend (AbortSignal) -> Unit) {
        check(active == null) { "Agent is already processing." }
        val run = JsRun(managed)
        active = run
        try {
            block(AbortSignal { run.controller.signal.aborted == true })
        } finally {
            if (managed) state.messages = values.exports(core.state.messages)
            if (run.started) clearTransient()
            published = undefined
            active = null
            run.finish()
        }
    }

    private suspend fun run(prompts: List<Message>?) = withRun(false) { abort ->
        val context = AgentContext(values.messages(state.messages), values.tools(state.tools))
        core.configure(sessionConfig(managedSession = false))
        core.run(prompts, abort, context) { values.model(state.model) }
    }

    fun prompt(input: dynamic, images: dynamic = undefined): Promise<dynamic> = startPromise {
        check(active == null) {
            "Agent is already processing a prompt. Use steer() or followUp() to queue messages, or wait for completion."
        }
        val messages = when {
            jsTypeOf(input) == "string" -> {
                val content = arrayOf(json("type" to "text", "text" to input)).asDynamic().concat(images ?: js("[]"))
                listOf(values.message(json("role" to "user", "content" to content, "timestamp" to nowMs().toDouble())))
            }
            js("Array.isArray(input)").unsafeCast<Boolean>() -> values.messages(input)
            else -> listOf(values.message(input))
        }
        run(messages)
        undefined
    }

    fun resume(): Promise<dynamic> = startPromise {
        check(active == null) { "Agent is already processing. Wait for completion before continuing." }
        run(null)
        undefined
    }
}
