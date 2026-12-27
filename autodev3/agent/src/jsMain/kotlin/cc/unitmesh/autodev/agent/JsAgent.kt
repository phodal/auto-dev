@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import kotlin.js.Promise
import kotlin.js.json

private fun toSet(values: Array<String>): dynamic = js("new Set(values)")
private fun modeName(mode: QueueMode) = if (mode == QueueMode.ALL) "all" else "one-at-a-time"

@JsExport
class JsAgentState internal constructor(
    private val core: Agent,
    private val values: JsValues,
    initial: dynamic
) {
    var messages: dynamic = values.exports(core.state.messages)
        set(value) { field = value.slice() }
    var tools: dynamic = initial?.tools?.slice() ?: js("[]")
        set(value) { field = value.slice() }
    var model: dynamic = values.exportModel(core.state.model)
    var thinkingLevel: String = core.state.thinkingLevel
    val systemPrompt: String get() = Transcript.systemPrompt(values.messages(messages))
    val isStreaming: Boolean get() = core.state.isStreaming
    val pendingToolCalls: dynamic get() = toSet(core.state.pendingToolCalls.toTypedArray())
    val streamingMessage: dynamic get() = core.state.streamingMessage?.let { values.export(it) } ?: undefined
    val errorMessage: dynamic get() = core.state.errorMessage ?: undefined
}

@JsExport
class JsAgent(val options: dynamic) {
    private var controller: dynamic = undefined
    val signal: dynamic get() = controller?.signal ?: undefined
    @JsExport.Ignore
    val values = JsValues { signal }
    private val initial: dynamic = options.initialState
    @JsExport.Ignore
    val core = Agent(
        values.config(
            options, values.model(initial?.model), initial?.thinkingLevel as? String ?: "off",
            options.streamFunction, stateful = true
        ),
        values.messages(initial?.messages),
        values.tools(initial?.tools),
        initial?.systemPrompt as? String,
        queueMode(options.steeringMode),
        queueMode(options.followUpMode)
    )
    val state = JsAgentState(core, values, initial)

    init {
        core.subscribe { event, _ ->
            if (event is AgentEvent.MessageEnd) state.messages.push(values.export(event.message))
        }
    }

    var steeringMode: String
        get() = modeName(core.steeringMode)
        set(value) { core.steeringMode = queueMode(value) }
    var followUpMode: String
        get() = modeName(core.followUpMode)
        set(value) { core.followUpMode = queueMode(value) }

    fun subscribe(listener: dynamic): () -> Unit = core.subscribe { event, _ ->
        resolve(listener(values.event(event), signal))
    }
    fun steer(message: dynamic) = core.steer(values.message(message))
    fun followUp(message: dynamic) = core.followUp(values.message(message))
    fun clearSteeringQueue() = core.clearSteeringQueue()
    fun clearFollowUpQueue() = core.clearFollowUpQueue()
    fun clearAllQueues() = core.clearAllQueues()
    fun hasQueuedMessages() = core.hasQueuedMessages()
    fun peekQueuedMessages(): dynamic = values.exports(core.peekQueuedMessages())
    fun waitForIdle(): Promise<dynamic> = startPromise {
        core.waitForIdle()
        undefined
    }

    fun reset() {
        if (!core.state.isStreaming) core.replaceMessages(values.messages(state.messages))
        core.reset()
        state.messages = values.exports(core.state.messages)
    }

    fun abort() {
        core.abort()
        controller?.abort()
    }

    @JsExport.Ignore
    fun standaloneStream(params: dynamic, provider: dynamic): ModelStream = values.stream(params, provider, standalone = true)

    @JsExport.Ignore
    fun sessionConfig(): LoopConfig = values.config(
        copyJs(options), values.model(state.model), state.thinkingLevel,
        options.streamFunction, stateful = true
    )

    @JsExport.Ignore
    suspend fun managed(block: suspend (AbortSignal) -> Unit) {
        check(controller == null) { "Agent is already processing" }
        controller = js("new AbortController()")
        try {
            block(AbortSignal { signal?.aborted == true })
        } finally {
            state.messages = values.exports(core.state.messages)
            controller = undefined
        }
    }

    private suspend fun run(prompts: List<Message>?) {
        val owned = controller == null
        if (owned) {
            controller = js("new AbortController()")
        }
        try {
            if (owned) {
                core.replaceMessages(values.messages(state.messages))
                core.replaceTools(values.tools(state.tools))
                core.configure(sessionConfig())
            }
            val abort = AbortSignal { signal?.aborted == true }
            if (prompts == null) core.resume(abort) else core.prompt(prompts, abort)
        } finally {
            if (owned) controller = undefined
        }
    }

    fun prompt(input: dynamic, images: dynamic = undefined): Promise<dynamic> = startPromise {
        val messages = when {
            jsTypeOf(input) == "string" -> listOf(Message.user(input as String, mapJs(images, ::asObject)))
            js("Array.isArray(input)").unsafeCast<Boolean>() -> values.messages(input)
            else -> listOf(values.message(input))
        }
        run(messages)
        undefined
    }

    fun resume(): Promise<dynamic> = startPromise {
        run(null)
        undefined
    }
}
