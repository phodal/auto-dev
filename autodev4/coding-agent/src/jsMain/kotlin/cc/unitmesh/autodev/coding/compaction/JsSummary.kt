@file:OptIn(ExperimentalJsExport::class)
@file:Suppress("UNUSED_PARAMETER")

package cc.unitmesh.autodev.coding.compaction

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.ai.Message
import kotlin.js.Promise
import kotlin.js.json
import kotlinx.coroutines.*

private suspend fun resolve(value: dynamic): dynamic =
    if (value != null && jsTypeOf(value.then) == "function") value.unsafeCast<Promise<dynamic>>().await() else value

private fun request(native: dynamic, block: suspend (AbortSignal) -> dynamic): Promise<dynamic> =
    CoroutineScope(Dispatchers.Default).promise(start = CoroutineStart.UNDISPATCHED) {
        val signal = AbortSignal { native?.aborted == true }
        val abort: () -> Unit = { signal.abort() }
        native?.addEventListener("abort", abort)
        try {
            block(signal)
        } finally {
            native?.removeEventListener("abort", abort)
        }
    }

// The host supplies either a Pi-style stream or a completion callback. No ambient provider lookup.
private suspend fun complete(
    model: dynamic, context: dynamic, options: dynamic, streamFn: dynamic, completeSimple: dynamic,
): dynamic {
    val opts = js("Object").assign(json(), options)
    opts.cacheRetention = "none"
    if (opts.sessionId == null) opts.sessionId = routingId()
    if (streamFn != null) {
        val stream = resolve(streamFn(model, context, opts))
        return resolve(stream.result())
    }
    require(completeSimple != null) { "Supply streamFn or completeSimple for summarization" }
    return resolve(completeSimple(model, context, opts))
}

private fun summarizer(
    model: dynamic, apiKey: dynamic, headers: dynamic, native: dynamic, thinkingLevel: dynamic,
    streamFn: dynamic, env: dynamic, sessionId: dynamic, completeSimple: dynamic,
) = Summarizer { prompt, _ ->
    val options: dynamic = json(
        "apiKey" to apiKey, "headers" to headers, "signal" to native, "env" to env, "sessionId" to sessionId,
    )
    if (model.reasoning == true && thinkingLevel != null && thinkingLevel != "off") options.reasoning = thinkingLevel
    val context = json("messages" to summaryMessages(prompt).map { it.fields }.exportMessages())
    Message(decode(complete(model, context, options, streamFn, completeSimple)))
}

@JsExport fun jsGetSummarizationFailure(response: dynamic, label: String): dynamic =
    getSummarizationFailure(Message(decode(response)), label) ?: undefined

@JsExport
fun jsCompleteSummarization(
    model: dynamic, context: dynamic, options: dynamic, streamFn: dynamic = undefined,
    retry: dynamic = undefined, callbacks: dynamic = undefined, completeSimple: dynamic = undefined,
): Promise<dynamic> = request(options?.signal) { signal ->
    signal.withAbort<dynamic> { complete(model, context, options, streamFn, completeSimple) }
}

@JsExport
fun jsGenerateSummaryWithUsage(
    messages: dynamic, model: dynamic, reserveTokens: dynamic = undefined, apiKey: dynamic = undefined,
    headers: dynamic = undefined, signal: dynamic = undefined, customInstructions: dynamic = undefined,
    previousSummary: dynamic = undefined, thinkingLevel: dynamic = undefined, streamFn: dynamic = undefined,
    env: dynamic = undefined, retry: dynamic = undefined, callbacks: dynamic = undefined,
    sessionId: dynamic = undefined, completeSimple: dynamic = undefined,
): Promise<dynamic> = request(signal) { abort ->
    val provider = summarizer(model, apiKey, headers, signal, thinkingLevel, streamFn, env, sessionId, completeSimple)
    val result = generateSummaryWithUsage(
        records(messages), provider, abort, customInstructions as? String, previousSummary as? String,
    )
    json("text" to result.text, "usage" to (result.usage?.export() ?: undefined))
}

@JsExport
fun jsGenerateSummary(
    messages: dynamic, model: dynamic, reserveTokens: dynamic = undefined, apiKey: dynamic = undefined,
    headers: dynamic = undefined, signal: dynamic = undefined, customInstructions: dynamic = undefined,
    previousSummary: dynamic = undefined, thinkingLevel: dynamic = undefined, streamFn: dynamic = undefined,
    env: dynamic = undefined, retry: dynamic = undefined, callbacks: dynamic = undefined,
    sessionId: dynamic = undefined, completeSimple: dynamic = undefined,
): Promise<dynamic> = jsGenerateSummaryWithUsage(
    messages, model, reserveTokens, apiKey, headers, signal, customInstructions, previousSummary,
    thinkingLevel, streamFn, env, retry, callbacks, sessionId, completeSimple,
).then<dynamic> { result: dynamic -> result.text }

@JsExport
fun jsCompact(
    preparation: dynamic, model: dynamic, apiKey: dynamic = undefined, headers: dynamic = undefined,
    customInstructions: dynamic = undefined, signal: dynamic = undefined, thinkingLevel: dynamic = undefined,
    streamFn: dynamic = undefined, env: dynamic = undefined, retry: dynamic = undefined,
    callbacks: dynamic = undefined, sessionId: dynamic = undefined, completeSimple: dynamic = undefined,
): Promise<dynamic> = request(signal) { abort ->
    val provider = summarizer(model, apiKey, headers, signal, thinkingLevel, streamFn, env, sessionId, completeSimple)
    val p = CompactionPreparation(
        preparation.firstKeptEntryId as String, records(preparation.messagesToSummarize),
        records(preparation.turnPrefixMessages), preparation.tokensBefore as Int, preparation.previousSummary as? String,
        fileOps(preparation.fileOps), settings(preparation.settings),
    )
    val result = compact(p, provider, abort, customInstructions as? String)
    json(
        "summary" to result.summary, "firstKeptEntryId" to result.firstKeptEntryId, "tokensBefore" to result.tokensBefore,
        "usage" to (result.usage?.export() ?: undefined), "details" to result.details.toJson().export(),
    )
}

@JsExport
fun jsGenerateBranchSummary(entries: dynamic, options: dynamic): Promise<dynamic> = request(options.signal) { signal ->
    val provider = summarizer(
        options.model, options.apiKey, options.headers, options.signal, options.thinkingLevel,
        options.streamFn, options.env, undefined, options.completeSimple,
    )
    val window = (options.model.contextWindow as? Number)?.toInt() ?: 128000
    val reserve = (options.reserveTokens as? Number)?.toInt() ?: DEFAULT_COMPACTION_SETTINGS.reserveTokens
    try {
        val result = generateBranchSummary(
            records(entries), provider, signal, window - reserve,
            options.customInstructions as? String, options.replaceInstructions == true,
        )
        val output = result.details.toJson().export()
        output.summary = result.summary
        output.usage = result.usage?.export() ?: undefined
        output
    } catch (failure: SummaryFailure) {
        json("error" to failure.message)
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        json("aborted" to true)
    }
}
