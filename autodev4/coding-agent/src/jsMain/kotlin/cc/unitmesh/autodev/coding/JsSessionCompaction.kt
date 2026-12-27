package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.compaction.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlin.js.json

private fun JsAgentSession.summaryRetryEvent(event: RetryEvent): dynamic = when (event) {
    is RetryEvent.Scheduled -> json(
        "type" to "summarization_retry_scheduled", "attempt" to event.attempt,
        "maxAttempts" to event.maxAttempts, "delayMs" to event.delayMs.toDouble(), "errorMessage" to event.error
    )
    RetryEvent.AttemptStart -> json(
        "type" to "summarization_retry_attempt_start", "source" to "compaction", "reason" to compactionReason
    )
    is RetryEvent.Finished -> json("type" to "summarization_retry_finished")
}

/** Snapshot request routing before resolving credentials. Never serialize provider secrets in the journal. */
internal fun JsAgentSession.summaryStream(defaultStream: dynamic): Summarizer {
    val selected = model
    val reasoning = thinkingLevel
    val provider = agent.options.streamFunction
    val required = provider === defaultStream
    val runtime = modelRuntime
    return Summarizer { prompt, signal ->
        try {
            val credentials = if (runtime?.getAuth == null) null else try {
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
            val params = json(
                "apiKey" to auth?.apiKey, "headers" to auth?.headers, "env" to credentials?.env,
                "getApiKey" to (if (credentials == null) agent.options.getApiKey else undefined)
            )
            val stream = agent.standaloneStream(params, provider)
            val policy = retryPolicy(settingsManager?.getRetrySettings())
            val retrying = ModelStream { request, emit ->
                retryAssistantCall(policy, request.signal, { event ->
                    notifySummaryRetry(summaryRetryEvent(event))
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
