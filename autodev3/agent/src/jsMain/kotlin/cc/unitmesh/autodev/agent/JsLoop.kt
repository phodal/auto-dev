@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import kotlin.js.Promise
import kotlin.js.json

private var fallback: dynamic = undefined

@JsExport
fun setDefaultStreamFn(streamFn: dynamic) {
    fallback = streamFn
}

@JsExport
fun getDefaultStreamFn(): dynamic {
    check(fallback != null) { "No default stream function configured. Pass streamFn explicitly or call setDefaultStreamFn()." }
    return fallback
}

// This identity applies only to the Pi-compatible JavaScript API. Native providers use host policy.
@JsExport
val DEFAULT_AGENT_IDENTITY: dynamic = json(
    "client" to "pi-agent-core",
    "attribution" to json("name" to "pi", "url" to "https://pi.dev", "categories" to arrayOf("cli-agent"))
)

private fun identity(overrides: dynamic): dynamic {
    val result = copyJs(DEFAULT_AGENT_IDENTITY)
    if (overrides != null) {
        for (field in listOf("client", "attribution", "userAgent", "version")) {
            if (overrides[field] !== undefined) result[field] = overrides[field]
        }
    }
    return result
}

private fun iteratorOf(source: dynamic): dynamic = js("source[Symbol.asyncIterator]()")

internal fun JsValues.stream(options: dynamic, provider: dynamic, standalone: Boolean = false) = ModelStream { request, emit ->
    val params = copyJs(options)
    if (request.options.isNotEmpty()) js("Object").assign(params, asJs(request.options))
    // The host owns routing. A supplied agent can deliberately omit its provider cache key.
    if (standalone) params.sessionId = request.sessionId ?: undefined
    params.model = exportModel(request.model)
    params.identity = identity(options.identity)
    params.reasoning = request.thinkingLevel.takeUnless { it == "off" } ?: undefined
    params.signal = nativeSignal()
    if (options.getApiKey != null) {
        val key = resolve(options.getApiKey(request.model.provider)) as? String
        if (!key.isNullOrEmpty()) params.apiKey = key
    }
    val context = json("messages" to exports(request.messages))
    val response = resolve(hostCall { provider(params.model, context, params) })
    val iterator = iteratorOf(response)
    while (true) {
        val next = resolve(iterator.next())
        if (next.done == true) break
        val item = next.value
        if (item.type == "done" || item.type == "error") break
        if (item.partial != null) {
            // A push-based provider can buffer more deltas than a suspending observer has consumed.
            // Honor cancellation before forwarding any more of that buffered content.
            if (request.signal.aborted && item.type != "start") {
                if (iterator["return"] != null) resolve(iterator["return"]())
                return@ModelStream message(js("Object").assign(json(), item.partial, json(
                    "stopReason" to "aborted", "errorMessage" to "Request aborted"
                )))
            }
            emit(AssistantFrame(item.type as String, Message(asObject(item.partial)), asObject(item)))
        }
    }
    message(resolve(response.result()))
}

internal fun JsValues.config(
    options: dynamic,
    model: Model,
    level: String,
    provider: dynamic,
    stateful: Boolean
) = LoopConfig(
    model = model,
    stream = stream(options, provider),
    thinkingLevel = level,
    sessionId = options.sessionId as? String,
    toolExecution = executionMode(options.toolExecution),
    hooks = hooks(options),
    transformContext = { source, _ ->
        if (options.transformContext == null) source
        else messages(resolve(options.transformContext(exports(source), nativeSignal())))
    },
    convertToLlm = { source ->
        if (options.convertToLlm == null) source.filter { it.isModelMessage }
        else messages(resolve(options.convertToLlm(exports(source))))
    },
    prepareRequest = { context, selected, reasoning, _ ->
        if (options.prepareRequest == null) null else {
            val args = json("context" to exportContext(context), "model" to exportModel(selected), "thinkingLevel" to reasoning)
            update(resolve(hostCall { options.prepareRequest(args, nativeSignal()) }))
        }
    },
    prepareNextTurn = { previous, _ ->
        when {
            stateful && options.prepareNextTurnWithContext != null ->
                update(resolve(options.prepareNextTurnWithContext(turn(previous), nativeSignal())))
            options.prepareNextTurn == null -> null
            stateful -> update(resolve(options.prepareNextTurn(nativeSignal())))
            else -> update(resolve(options.prepareNextTurn(turn(previous))))
        }
    },
    finishTurn = { completed, _ ->
        val result = if (options.finishTurn == null) null else resolve(options.finishTurn(turn(completed), nativeSignal()))
        when (result?.action) {
            "end" -> TurnAction.END
            "continue" -> TurnAction.CONTINUE
            else -> null
        }
    },
    steering = {
        if (options.getSteeringMessages == null) emptyList() else messages(resolve(options.getSteeringMessages()))
    },
    followUp = {
        if (options.getFollowUpMessages == null) emptyList() else messages(resolve(options.getFollowUpMessages()))
    }
)

@JsExport
fun jsCheckContinuation(context: dynamic) {
    checkContinuation(JsValues { undefined }.messages(context.messages))
}

@JsExport
fun jsRunAgentLoop(
    prompts: dynamic, initial: dynamic, config: dynamic, emit: dynamic, signal: dynamic, streamFn: dynamic
): Promise<dynamic> = startPromise {
    val bridge = JsValues { signal }
    val abort = AbortSignal { signal?.aborted == true }
    val settings = bridge.config(
        config, bridge.model(config.model), config.reasoning as? String ?: "off",
        streamFn ?: getDefaultStreamFn(), stateful = false
    )
    val sink: EventSink = { event -> resolve(emit(bridge.event(event))) }
    val context = bridge.context(initial)
    val result = if (prompts == null) runAgentLoopContinue(context, settings, abort, sink)
    else runAgentLoop(bridge.messages(prompts), context, settings, abort, sink)
    bridge.exports(result)
}

@JsExport
fun runToolCall(raw: dynamic, options: dynamic): Promise<dynamic> = startPromise {
    val bridge = JsValues { options.signal }
    val outcome = runToolCall(
        ToolCall(asObject(raw)),
        bridge.message(options.assistantMessage),
        bridge.context(options.context),
        bridge.tools(options.tools),
        bridge.hooks(options),
        AbortSignal { options.signal?.aborted == true }
    ) { result ->
        if (options.onUpdate != null) resolve(options.onUpdate(asJs(result.fields)))
    }
    bridge.outcome(outcome)
}

@JsExport
fun jsRunProxy(model: dynamic, context: dynamic, options: dynamic, emit: dynamic): Promise<dynamic> =
    startPromise { runProxy(model, context, options) { emit(it) } }
