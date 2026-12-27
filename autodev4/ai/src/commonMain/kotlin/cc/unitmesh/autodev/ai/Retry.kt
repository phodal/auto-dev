package cc.unitmesh.autodev.ai

import cc.unitmesh.autodev.ai.projection.isContextOverflow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class RetryPolicy(
    val enabled: Boolean = true,
    val maxRetries: Int = 3,
    val baseDelayMs: Long = 2_000,
    val maxAgentDelayMs: Long = 60_000
) {
    init { require(maxRetries >= 0 && baseDelayMs >= 0 && maxAgentDelayMs >= 0) }

    fun shouldRetry(message: Message, attempt: Int): Boolean =
        enabled && attempt < maxRetries && !isContextOverflow(message) && isRetryableAssistantError(message)

    fun delayMs(attempt: Int): Long {
        var delay = baseDelayMs.coerceAtMost(maxAgentDelayMs)
        if (delay == 0L) return 0
        repeat((attempt.coerceIn(1, 64) - 1)) {
            if (delay > maxAgentDelayMs / 2) return maxAgentDelayMs
            delay *= 2
        }
        return delay
    }
}

// Provider vocabulary follows pi-ai's retry policy. A permanent account limit wins over status 429.
private fun patterns(vararg groups: String) = Regex(groups.joinToString("|"), RegexOption.IGNORE_CASE)
private val permanent = patterns(
    "GoUsageLimitError|FreeUsageLimitError|Monthly usage limit reached|available balance",
    "insufficient_quota|out of budget|quota exceeded|billing",
    "subscription_sharing_(workplace_individual_)?usage_limit_exceeded",
    """"code"\s*:\s*"?1308(?![0-9])""",
    "reached (your monthly|today's) .*?(allowance|limit)|Monthly Google AI Ultra allowance reached",
    "is not available on the Google AI Ultra plan"
)
private val transient = patterns(
    "overloaded|server_busy|servers are currently busy|currently experiencing high demand",
    "model is at capacity|admission ceiling|rate.?limit|too many requests|^throttling error:",
    "rate increased too quickly|(^|[^a-z0-9])(429|500|502|503|504|520|524|525)(?![a-z0-9])",
    "service.?(is.?)?(temporarily.?)?unavailable|provider.?(is.?)?temporarily.?unavailable",
    "server.?error|internal.?error|provider.?returned.?(an.?)?error", """"type"\s*:\s*"api_error"""",
    "exceeded request buffer limit while retrying upstream|unable to forward upstream",
    "upstream.?request.?failed|upstream_stream_read_error|stream was interrupted",
    "http/?2 stream failed|upstream.?sse.?stream.?failed|network.?error|connection.?(error|refused|lost|closed)",
    "other side closed|fetch failed|request to \\S+ failed, reason:|getaddrinfo",
    "(^|[^a-z0-9_])(ECONNRESET|ECONNABORTED|ECONNREFUSED|ETIMEDOUT|EPIPE)(?![a-z0-9_])",
    "connection reset by peer|ENOTFOUND|EAI_AGAIN|upstream.?connect|reset before headers",
    "socket hang up|socket connection was closed|timed? out|timeout|terminated|schema_enforcement_failed",
    "websocket.?(closed|error|connection.?limit.?reached)|ended without",
    "stream ended before (message_stop|a terminal response event)|http2 request did not get a response",
    "provider finish_reason: error|provider stopped with: (error|malformed_response)",
    "returned an empty response|stopped before completing the response|stream disconnected before completion",
    "cut short after the reply had begun|ended the response before it was complete",
    "connection to the provider was reset|reported a failure while generating the response",
    "pending stream has been canceled|retry delay|(you can|please) retry your request",
    "try your request again|repeat the request later|ResourceExhausted|subscription_sharing_(usage|user)_unavailable"
)

fun isRetryableAssistantError(message: Message): Boolean {
    if (message.stopReason != StopReason.ERROR) return false
    val error = message.fields.string("errorMessage") ?: return false
    return !permanent.containsMatchIn(error) && transient.containsMatchIn(error)
}

sealed interface RetryEvent {
    data class Scheduled(val attempt: Int, val maxAttempts: Int, val delayMs: Long, val error: String) : RetryEvent
    data object AttemptStart : RetryEvent
    data class Finished(val success: Boolean, val attempt: Int, val error: String? = null) : RetryEvent
}

/** Retries an assistant request only. The caller is responsible for not replaying completed tool calls. */
suspend fun retryAssistantCall(
    policy: RetryPolicy?,
    signal: AbortSignal = AbortSignal(),
    onEvent: suspend (RetryEvent) -> Unit = {},
    produce: suspend () -> Message
): Message {
    if (policy == null || !policy.enabled) return produce()
    var attempt = 0
    while (true) {
        val reply = produce()
        val error = reply.fields.string("errorMessage")
        if (signal.aborted && attempt > 0) {
            onEvent(RetryEvent.Finished(false, attempt, error))
            return reply
        }
        if (!policy.shouldRetry(reply, attempt)) {
            if (attempt > 0) {
                val failed = reply.stopReason == StopReason.ERROR
                onEvent(RetryEvent.Finished(!failed && reply.stopReason != StopReason.ABORTED, attempt, error.takeIf { failed }))
            }
            return reply
        }
        val delay = policy.delayMs(++attempt)
        onEvent(RetryEvent.Scheduled(attempt, policy.maxRetries, delay, error ?: "Unknown error"))
        if (delay > 0) withTimeoutOrNull(delay) { signal.awaitAbort() }
        if (signal.aborted) {
            onEvent(RetryEvent.Finished(false, attempt, error))
            return Message(JsonObject(reply.fields - "errorMessage" + ("stopReason" to JsonPrimitive("aborted"))))
        }
        onEvent(RetryEvent.AttemptStart)
    }
}
