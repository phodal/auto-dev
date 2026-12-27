package cc.unitmesh.autodev.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.random.Random
import kotlin.time.Instant

data class ProviderErrorResponse(val status: Number, val headers: Map<String, String>)

class ProviderRequestException(
    message: String,
    val status: Number? = null,
    val headers: Map<String, String> = emptyMap(),
    cause: Throwable? = null,
) : Exception(message, cause)

class ProviderRequestAbortedException : CancellationException("Request aborted")

/** Only the status and timing are safe for delivery to the session journal. */
internal class RetryDelayExceeded(
    val limit: String,
    val status: Int?,
    cause: ProviderRequestException
) : IllegalStateException("$limit. ${cause.message}", cause) {
    val diagnostic: String get() = when (status) {
        429 -> "$limit. HTTP 429 (rate limited)"
        null -> limit
        else -> "$limit. HTTP $status"
    }
}

data class ProviderRetryOptions(
    val maxRetries: Number = 0,
    val maxRetryDelayMs: Number = 60_000,
    val signal: AbortSignal = AbortSignal(),
    val noRetryStatuses: Collection<Number> = emptyList(),
    val onErrorResponse: suspend (ProviderErrorResponse) -> Unit = {},
)

private val providerBackoff = RetryPolicy(baseDelayMs = 500, maxAgentDelayMs = 8_000)
private val floatPrefix = Regex("^[+-]?(?:Infinity|(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?)")
private val httpDate = Regex("^[A-Za-z]{3}, ([0-9]{2}) ([A-Za-z]{3}) ([0-9]{4}) ([0-9]{2}:[0-9]{2}:[0-9]{2}) GMT$")
private val months = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

private fun parseFloatPrefix(value: String): Double =
    when (val prefix = floatPrefix.find(value.trimStart { it.isWhitespace() || it == '\uFEFF' })?.value) {
        "Infinity", "+Infinity" -> Double.POSITIVE_INFINITY
        "-Infinity" -> Double.NEGATIVE_INFINITY
        else -> prefix?.toDoubleOrNull() ?: Double.NaN
    }

private fun retryDateDelay(value: String): Double {
    val match = httpDate.matchEntire(value.trim())
    val timestamp = if (match != null) {
        val (day, month, year, time) = match.destructured
        val monthNumber = (months.indexOfFirst { it.equals(month, ignoreCase = true) } + 1)
            .toString().padStart(2, '0')
        "$year-$monthNumber-${day}T${time}Z"
    } else value.trim()
    return try {
        Instant.parse(timestamp).toEpochMilliseconds().toDouble() - nowMs()
    } catch (_: IllegalArgumentException) {
        Double.NaN
    }
}

private fun ProviderRequestException.header(name: String): String? =
    headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

private fun ProviderRequestException.retryable(): Boolean = when (header("x-should-retry")) {
    "true" -> true
    "false" -> false
    else -> when (val code = status?.toDouble()) {
        null, 408.0, 409.0, 429.0 -> true
        else -> code >= 500
    }
}

private val codexQuota = Regex(
    "GoUsageLimitError|FreeUsageLimitError|Monthly usage limit reached|available balance|" +
        "insufficient_quota|out of budget|quota exceeded|billing", RegexOption.IGNORE_CASE
)
private val codexTransient = Regex(
    "rate.?limit|overloaded|service.?unavailable|upstream.?connect|connection.?refused", RegexOption.IGNORE_CASE
)
private val codexUsage = Regex("usage_limit_reached|usage_not_included|rate_limit_exceeded", RegexOption.IGNORE_CASE)

internal fun codexConnectionFailure(name: String?, message: String): ProviderRequestException? {
    if (name == "AbortError" || message == "Request was aborted" || "usage limit" in message) return null
    return ProviderRequestException("Connection failed")
}

/** Codex SSE consults retry headers only for transient HTTP errors. Other failures go
 * through its connection backoff unless the decoded error reports a usage limit.
 * Never put the response text into an exception or diagnostic. */
internal fun codexRetryFailure(
    status: Int, headers: Map<String, String>, text: String,
): ProviderRequestException? {
    if (status == 429 && codexQuota.containsMatchIn(text)) return null
    if (status == 429 || status == 500 || status in 502..504 || codexTransient.containsMatchIn(text)) {
        return ProviderRequestException("HTTP $status", status, headers)
    }
    val error = try {
        (Json.parseToJsonElement(text) as? JsonObject)?.get("error") as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }
    val code = error?.string("code")?.ifEmpty { null } ?: error?.string("type").orEmpty()
    if (codexUsage.containsMatchIn(code) || "usage limit" in (error?.string("message") ?: text)) return null
    return ProviderRequestException("HTTP $status", status)
}

private fun retryDelay(
    error: ProviderRequestException,
    retryIndex: Int,
    maxDelayMs: Double,
    dateDelay: (String) -> Double,
    random: () -> Double,
    codexSse: Boolean,
): Double {
    fun number(value: String): Double {
        if (!codexSse) return parseFloatPrefix(value)
        return value.trim().ifEmpty { "0" }.toDoubleOrNull() ?: Double.NaN
    }
    val milliseconds = error.header("retry-after-ms")?.let(::number)
    val serverDelay = milliseconds?.takeIf { it.isFinite() } ?: error.header("retry-after")
        ?.takeIf { it.isNotEmpty() }?.let {
            val seconds = number(it)
            if (seconds.isNaN()) dateDelay(it) else seconds * 1000
        }?.takeIf { it.isFinite() }
    if (serverDelay == null) {
        if (codexSse) return 1000.0 * 2.0.pow(retryIndex)
        return providerBackoff.delayMs(retryIndex + 1) * (1 - random() * 0.25)
    }
    if (maxDelayMs > 0 && serverDelay > maxDelayMs) {
        val seconds = ceil(serverDelay / 1000).toLong()
        val maxSeconds = ceil(maxDelayMs / 1000).toLong()
        val status = if (codexSse) null else error.status?.toInt()
        throw RetryDelayExceeded("Server requested ${seconds}s retry delay (max: ${maxSeconds}s)", status, error)
    }
    return serverDelay.coerceAtLeast(0.0)
}

/** Retries an SDK request. Pass the same signal to the request to cancel an in-flight attempt. */
suspend fun <T> retryProviderRequest(
    options: ProviderRetryOptions = ProviderRetryOptions(),
    request: suspend () -> T,
): T = retryProviderRequest(options, ::retryDateDelay, { Random.nextDouble() }, { delayMs ->
    withTimeoutOrNull(delayMs.toLong()) { options.signal.awaitAbort() }
}, request = request)

internal suspend fun <T> retryProviderRequest(
    options: ProviderRetryOptions,
    dateDelay: (String) -> Double,
    random: () -> Double,
    wait: suspend (Double) -> Unit,
    classify: (Throwable) -> ProviderRequestException? = { it as? ProviderRequestException },
    codexSse: Boolean = false,
    request: suspend () -> T,
): T {
    val limit = options.maxRetries.toDouble()
    require(limit.isFinite() && limit in 0.0..Int.MAX_VALUE.toDouble() && limit % 1.0 == 0.0) {
        "maxRetries must be a non-negative integer"
    }
    val maxDelay = options.maxRetryDelayMs.toDouble()
    require(maxDelay.isFinite() && maxDelay >= 0.0) { "Invalid maximum retry delay" }
    var remaining = limit.toInt()
    var retryIndex = 0
    val signal = options.signal
    while (true) {
        currentCoroutineContext().ensureActive()
        if (signal.aborted) throw ProviderRequestAbortedException()
        try {
            return request()
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            if (failure is CancellationException) throw failure
            if (signal.aborted) throw ProviderRequestAbortedException()
            val initialError = classify(failure) ?: throw failure
            initialError.status?.let { options.onErrorResponse(ProviderErrorResponse(it, initialError.headers)) }
            if (remaining <= 0) throw failure
            val error = if (codexSse) initialError else classify(failure) ?: throw failure
            val status = error.status?.toDouble()
            if ((!codexSse && !error.retryable()) || (status != null && options.noRetryStatuses.any {
                    val excluded = it.toDouble()
                    excluded == status || (excluded.isNaN() && status.isNaN())
                })
            ) throw failure
            val delayMs = retryDelay(error, retryIndex, maxDelay, dateDelay, random, codexSse)
            remaining--
            if (codexSse || retryIndex < 4) retryIndex++
            if (signal.aborted) throw ProviderRequestAbortedException()
            wait(delayMs)
            if (signal.aborted) throw ProviderRequestAbortedException()
        }
    }
}
