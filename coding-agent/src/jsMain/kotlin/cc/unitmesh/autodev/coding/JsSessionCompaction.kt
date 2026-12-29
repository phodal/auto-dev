package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.compaction.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlin.js.json

private fun JsAgentSession.summaryRetryEvent(event: RetryEvent, source: String): dynamic = when (event) {
    is RetryEvent.Scheduled -> json(
        "type" to "summarization_retry_scheduled", "attempt" to event.attempt,
        "maxAttempts" to event.maxAttempts, "delayMs" to event.delayMs.toDouble(), "errorMessage" to event.error
    )
    RetryEvent.AttemptStart -> json(
        "type" to "summarization_retry_attempt_start", "source" to source,
        "reason" to if (source == "compaction") compactionReason else undefined
    )
    is RetryEvent.Finished -> json("type" to "summarization_retry_finished")
}

/** Snapshot request routing before resolving credentials. Never serialize provider secrets in the journal. */
internal fun JsAgentSession.summaryStream(defaultStream: dynamic, source: String = "compaction"): Summarizer {
    val selection = model
    val level = thinkingLevel
    val provider = agent.options.streamFunction
    val required = provider === defaultStream
    val runtime = modelRuntime
    return Summarizer { prompt, signal ->
        try {
            val route = routing.summaryRoute(selection, level)
            if (signal.aborted) throw CancellationException("Summarization aborted")
            val selected = route?.model ?: selection
            val reasoning = route?.thinkingLevel as? String ?: level
            // A runtime-owned stream resolves credentials itself. Replaying OAuth access as an
            // explicit API key would bypass its chosen auth method.
            val handled = runtimeResolvesAuth(provider, selected)
            val credentials = if (handled || runtime?.getAuth == null) null else try {
                resolve(runtime.getAuth(selected, json("signal" to agent.signal)))
            } catch (e: Exception) {
                if (required || signal.aborted) throw e
                null
            }
            if (required && runtime?.getAuth != null &&
                credentials?.auth?.apiKey == null && credentials?.auth?.headers == null) {
                throw SummaryFailure("No API key found for ${selected.provider}.")
            }
            val auth = credentials?.auth
            val target = if (auth?.baseUrl == null) selected else
                js("Object").assign(json(), selected, json("baseUrl" to auth.baseUrl))
            val params: dynamic = json()
            if (auth?.apiKey != null) params.apiKey = auth.apiKey
            if (auth?.headers != null) params.headers = auth.headers
            if (credentials?.env != null) params.env = credentials.env
            if (!handled && credentials == null && agent.options.getApiKey != null) params.getApiKey = agent.options.getApiKey
            val stream = agent.standaloneStream(params, provider)
            val policy = retryPolicy(settingsManager?.getRetrySettings())
            val retrying = ModelStream { request, emit ->
                retryAssistantCall(policy, request.signal, { event ->
                    notifySummaryRetry(summaryRetryEvent(event, source))
                }) { stream.stream(request, emit) }
            }
            modelSummarizer(agent.values.model(target), retrying, reasoning).summarize(prompt, signal)
        } catch (e: Exception) {
            if (e is CancellationException || e is SummaryFailure) throw e
            throw SummaryFailure(e.message ?: "Summary request failed")
        }
    }
}

internal suspend fun JsAgentSession.beforeCompact(
    preparation: CompactionPreparation, reason: CompactionReason, instructions: String?, willRetry: Boolean = false
): CompactionDecision {
    val reasonName = reason.name.lowercase()
    compactionReason = reasonName
    if (extensionRunner?.emit == null) return CompactionDecision.Default
    val event = json(
        "type" to "session_before_compact", "reason" to reasonName, "willRetry" to willRetry,
        "preparation" to exportPreparation(preparation), "branchEntries" to sessionManager.getBranch(),
        "customInstructions" to (instructions ?: undefined), "signal" to agent.signal
    )
    val result = resolve(extensionRunner.emit(event))
    if (result?.cancel == true) return CompactionDecision.Cancel
    val replacement = result?.compaction ?: return CompactionDecision.Default
    return CompactionDecision.Replace(
        replacement.summary, replacement.firstKeptEntryId, replacement.tokensBefore,
        if (replacement.usage == null) null else asObject(replacement.usage),
        if (replacement.details == null) null else Json.parseToJsonElement(JSON.stringify(replacement.details))
    )
}

internal suspend fun JsAgentSession.compactionFinished(event: CompactionEvent.End) {
    compactionReason = null
    val success = event.result != null
    val notification = json(
        "type" to (if (success) "session_compact" else "session_compact_failed"),
        "fromExtension" to (event.result?.fromExtension == true), "reason" to event.reason.name.lowercase(),
        "willRetry" to event.willRetry
    )
    if (success) notification["compactionEntry"] = sessionManager.getLeafEntry()
    else {
        notification["aborted"] = event.aborted
        notification["errorMessage"] = event.errorMessage ?: undefined
    }
    resolve(_emitExtensionEvent(notification))
}
