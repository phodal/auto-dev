package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.catalog.calculateCost
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.*

internal fun JsonObject.enabled(key: String, default: Boolean = false) =
    (this[key] as? JsonPrimitive)?.booleanOrNull ?: default

/** Per-request state. Keep protocol parsing separate from HTTP and cooperative cancellation. */
internal interface StreamingCompletion {
    val terminal: Boolean get() = false
    suspend fun start()
    fun decode(data: String): JsonObject = Json.parseToJsonElement(data).jsonObject
    suspend fun chunk(chunk: JsonObject)
    suspend fun finish(): Message
    fun failure(reason: StopReason, error: String): Message
    suspend fun httpFailure(status: Int, body: Flow<ByteArray>): String? = null
}

private class ReceiverFailure(val original: Exception) : Exception()
private class StreamComplete : Exception()

private suspend fun AbortSignal.checkActive() {
    currentCoroutineContext().ensureActive()
    if (aborted) throw CancellationException("Request aborted")
}

/** A callback failure belongs to the consumer. Never turn it into a provider error. */
internal suspend fun ModelRequest.streamHttp(
    transport: ChatHttpTransport,
    label: String,
    request: ModelRequest.() -> ChatHttpRequest,
    emit: suspend (AssistantFrame) -> Unit,
    decoder: (suspend (AssistantFrame) -> Unit) -> StreamingCompletion,
): Message {
    val output = decoder { frame ->
        signal.checkActive()
        try {
            emit(frame)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ReceiverFailure(e)
        }
    }
    val title = label.replaceFirstChar { it.uppercase() }
    var failure = "Invalid $label request"
    try {
        return coroutineScope {
            signal.checkActive()
            val http = request()
            val abort = launch {
                signal.awaitAbort()
                this@coroutineScope.cancel()
            }
            try {
                failure = "$title transport failed"
                transport.post(http) { status, body ->
                    if (status !in 200..299) {
                        failure = "$title HTTP $status"
                        output.httpFailure(status, body)?.let { failure = it }
                        error(failure)
                    }
                    failure = "Invalid or incomplete $label stream"
                    output.start()
                    try {
                        body.readEvents { data ->
                            signal.checkActive()
                            output.chunk(output.decode(data))
                            if (output.terminal) throw StreamComplete()
                        }
                    } catch (_: StreamComplete) {
                        // A terminal event closes a Responses stream even if HTTP stays open.
                    }
                }
                signal.checkActive()
                output.finish().also { signal.checkActive() }
            } finally {
                abort.cancel()
            }
        }
    } catch (e: ReceiverFailure) {
        throw e.original
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        if (signal.aborted) return output.failure(StopReason.ABORTED, "Request aborted")
        if (e is CancellationException) throw e
        // Upstream exceptions, headers and error bodies may contain credentials.
        return output.failure(StopReason.ERROR, failure)
    }
}

internal fun Model.usage(
    input: Long, output: Long, read: Long, write: Long, reasoning: Long?,
    totalTokens: Long = input + output + read + write, multiplier: Double = 1.0,
    cacheWrite1h: Long? = null, imageOutput: Long? = null,
    reportedTotal: Double? = null, explicitCostSource: Boolean = false,
): JsonObject {
    val counts = buildJsonObject {
        put("input", input)
        put("output", output)
        put("cacheRead", read)
        put("cacheWrite", write)
        cacheWrite1h?.let { put("cacheWrite1h", it) }
        reasoning?.let { put("reasoning", it) }
        imageOutput?.let { put("imageOutput", it) }
        put("totalTokens", totalTokens)
    }
    // Keep the placeholder for unpriced local models. Calculated estimates carry an explicit false.
    val cost = if (fields["cost"] is JsonObject || explicitCostSource || reportedTotal != null) {
        calculateCost(this, counts, multiplier, reportedTotal)
    } else emptyUsage().getValue("cost")
    return JsonObject(counts + ("cost" to cost))
}
