@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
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

private fun nativeAborted(native: dynamic): Boolean =
    native != null && jsTypeOf(native) != "undefined" && native.aborted == true

private fun stopped(signal: AbortSignal, native: dynamic): Boolean = signal.aborted || nativeAborted(native)

/** Stop waiting for a JS credential even when its provider ignores cancellation. */
private suspend fun AbortSignal.awaitJs(native: dynamic, callback: suspend () -> dynamic): dynamic {
    check(!stopped(this, native)) { "Request aborted" }
    val onAbort: () -> Unit = { abort() }
    native?.addEventListener("abort", onAbort, js("({ once: true })"))
    return try {
        coroutineScope {
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                awaitAbort()
                this@coroutineScope.cancel("Request aborted")
            }
            try {
                callback()
            } finally {
                watcher.cancel()
            }
        }
    } catch (failure: CancellationException) {
        currentCoroutineContext().ensureActive()
        throw IllegalStateException(if (aborted) "Request aborted" else "Callback cancelled", failure)
    } finally {
        native?.removeEventListener("abort", onAbort)
    }
}

private fun abortedMessage(model: Model) =
    Message.assistant(model, emptyList(), StopReason.ABORTED, error = "Request aborted")

/** Bind an injected JS provider to the same KMP runtime as the embedding host. */
fun JsValues.modelStream(options: dynamic, provider: dynamic): ModelStream =
    stream(options, provider, standalone = true)

internal fun JsValues.stream(options: dynamic, provider: dynamic, standalone: Boolean = false) = ScopedModelStream { request, emit, finish ->
    val params = copyJs(options)
    if (request.options.isNotEmpty()) js("Object").assign(params, asJs(request.options))
    // The host owns routing. A supplied agent can deliberately omit its provider cache key.
    if (standalone) params.sessionId = request.sessionId ?: undefined
    params.model = exportModel(request.model)
    params.identity = identity(options.identity)
    params.reasoning = request.thinkingLevel.takeUnless { it == "off" } ?: undefined
    params.signal = nativeSignal()
    if (options.getApiKey != null) {
        // An admitted queued turn forwards its existing abort state to the stream. A
        // credential that only arrives after this lookup was cancelled cannot start it.
        val lookup = hostCall { options.getApiKey(request.model.provider) }
        val key = if (lookup != null && jsTypeOf(lookup.then) == "function") {
            val pending = Promise.resolve<dynamic>(lookup)
            if (stopped(request.signal, params.signal)) {
                pending.catch { undefined }
                return@ScopedModelStream finish(abortedMessage(request.model))
            }
            val result = try {
                request.signal.awaitJs(params.signal) { resolve(pending) } as? String
            } catch (failure: Throwable) {
                if (stopped(request.signal, params.signal)) {
                    return@ScopedModelStream finish(abortedMessage(request.model))
                }
                throw failure
            }
            if (stopped(request.signal, params.signal)) {
                return@ScopedModelStream finish(abortedMessage(request.model))
            }
            result
        } else lookup as? String
        if (!key.isNullOrEmpty()) params.apiKey = key
    }
    val context = json("messages" to exports(request.messages))
    val response = resolve(hostCall { provider(params.model, context, params) })
    val iterator = hostCall { iteratorOf(response) }
    var exhausted = false
    var failed = false
    try {
        while (true) {
            val next = resolve(hostCall { iterator.next() })
            if (next.done == true) {
                exhausted = true
                break
            }
            val item = next.value
            if (item.type == "done" || item.type == "error") break
            if (item.partial != null) {
                // A push-based provider may already have buffered more deltas when the caller aborts.
                if (request.signal.aborted && item.type != "start") {
                    return@ScopedModelStream finish(message(js("Object").assign(json(), item.partial, json(
                        "stopReason" to "aborted", "errorMessage" to "Request aborted"
                    ))))
                }
                emit(AssistantFrame(item.type as String, Message(asObject(item.partial)), asObject(item)))
            }
        }
        val final = resolve(hostCall { response.result() })
        final.thinkingLevel = request.thinkingLevel
        finish(message(final))
    } catch (error: dynamic) {
        failed = true
        throw error
    } finally {
        // Match for-await-of: a terminal frame is an early return, not iterator exhaustion.
        if (!exhausted && iterator["return"] != null) {
            try {
                resolve(hostCall { iterator["return"]() })
            } catch (error: dynamic) {
                if (!failed) throw error
            }
        }
    }
}

// A fresh prompt owns a new history, while raw continuations share their caller's message array.
// Context replacement transfers that convention to the replacement array, never to an old session.
internal class JsLoopHistory(private var target: dynamic) {
    private var draft = false
    fun select(context: dynamic) {
        if (context != null) target = context.messages
    }

    fun before(event: dynamic) {
        if (target == null || event.message?.role != "assistant") return
        if (event.type != "message_start" && event.type != "message_update" && event.type != "message_end") return
        if (draft) target[target.length - 1] = event.message else target.push(event.message)
        draft = event.type != "message_end"
    }

    fun after(event: dynamic) {
        if (target != null && event.type == "message_end" && event.message.role != "assistant" &&
            event.message.role != "toolResult") {
            target.push(event.message)
        }
    }

    // Tool messages are published in call order, then committed as one batch before finishTurn.
    fun commitTools(results: dynamic) {
        if (target != null) for (index in 0 until (results.length as Int)) target.push(results[index])
    }
}

internal fun JsValues.config(
    options: dynamic,
    model: Model,
    level: String,
    provider: dynamic,
    stateful: Boolean,
    managedSession: Boolean = false,
    history: JsLoopHistory? = null
) = LoopConfig(
    model = model,
    stream = stream(options, provider),
    // Direct Pi agents let an injected stream observe the abort and settle its own result.
    // A managed host must stop before credential or permission resolution.
    forwardInitialAbort = !managedSession,
    thinkingLevel = level,
    sessionId = options.sessionId as? String,
    toolExecution = executionMode(options.toolExecution),
    hooks = hooks(options),
    transformContext = { source, _ ->
        if (options.transformContext == null) source
        else messages(resolve(hostCall { options.transformContext(exports(source), nativeSignal()) }))
    },
    convertToLlm = { source ->
        if (options.convertToLlm == null) source.filter { it.isModelMessage }
        else messages(resolve(hostCall { options.convertToLlm(exports(source)) }))
    },
    prepareRequest = { context, selected, reasoning, _ ->
        if (options.prepareRequest == null) null else {
            val args = json("context" to exportContext(context), "model" to exportModel(selected), "thinkingLevel" to reasoning)
            val selected = resolve(hostCall { options.prepareRequest(args, nativeSignal()) })
            history?.select(selected?.context)
            update(selected)
        }
    },
    prepareNextTurn = { previous, _ ->
        when {
            stateful && options.prepareNextTurnWithContext != null ->
                update(resolve(hostCall { options.prepareNextTurnWithContext(turn(previous), nativeSignal()) }))
            options.prepareNextTurn == null -> null
            stateful -> update(resolve(hostCall { options.prepareNextTurn(nativeSignal()) }))
            else -> {
                val selected = resolve(hostCall { options.prepareNextTurn(turn(previous)) })
                history?.select(selected?.context)
                update(selected)
            }
        }
    },
    finishTurn = { completed, _ ->
        if (completed.toolResults.isNotEmpty()) history?.commitTools(exports(completed.toolResults))
        val result = if (options.finishTurn == null) null else resolve(hostCall { options.finishTurn(turn(completed), nativeSignal()) })
        when (result?.action) {
            "end" -> TurnAction.END
            "continue" -> TurnAction.CONTINUE
            else -> null
        }
    },
    steering = {
        if (options.getSteeringMessages == null) emptyList() else messages(resolve(hostCall { options.getSteeringMessages() }))
    },
    followUp = {
        if (options.getFollowUpMessages == null) emptyList() else messages(resolve(hostCall { options.getFollowUpMessages() }))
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
    val history = JsLoopHistory(if (prompts == null) initial.messages else undefined)
    val settings = bridge.config(
        config, bridge.model(config.model), config.reasoning as? String ?: "off",
        streamFn ?: getDefaultStreamFn(), stateful = false, history = history
    )
    val sink: EventSink = { event ->
        val value = bridge.event(event)
        history.before(value)
        resolve(hostCall { emit(value) })
        history.after(value)
    }
    val context = bridge.context(initial)
    val result = if (prompts == null) runAgentLoopContinue(context, settings, abort, sink)
    else runAgentLoop(bridge.messages(prompts), context, settings, abort, sink)
    bridge.exports(result)
}

@JsExport
fun runToolCall(raw: dynamic, options: dynamic): Promise<dynamic> = startPromise {
    val bridge = JsValues { options.signal }
    val outcome = runToolCall(
        bridge.call(raw),
        bridge.message(options.assistantMessage),
        bridge.context(options.context),
        bridge.tools(options.tools),
        bridge.hooks(options),
        AbortSignal { options.signal?.aborted == true }
    ) { result ->
        if (options.onUpdate != null) resolve(hostCall { options.onUpdate(bridge.toolResult(result)) })
    }
    bridge.outcome(outcome)
}

@JsExport
fun jsRunProxy(model: dynamic, context: dynamic, options: dynamic, emit: dynamic): Promise<dynamic> =
    startPromise { runProxy(model, context, options) { emit(it) } }
