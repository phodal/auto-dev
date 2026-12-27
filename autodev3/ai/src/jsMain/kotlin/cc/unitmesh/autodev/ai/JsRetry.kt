@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai

import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.js.Promise

private fun messageOf(value: dynamic) = Message(Json.parseToJsonElement(JSON.stringify(value)).jsonObject)

fun retryPolicy(value: dynamic): RetryPolicy? = if (value == null) null else RetryPolicy(
    enabled = value.enabled == true,
    maxRetries = value.maxRetries as? Int ?: 0,
    baseDelayMs = (value.baseDelayMs as? Number)?.toLong() ?: 2_000,
    maxAgentDelayMs = (value.maxAgentDelayMs as? Number)?.toLong() ?: 60_000
)

@JsExport
fun retryDelayMs(policy: dynamic, attempt: Int): Double = requireNotNull(retryPolicy(policy)).delayMs(attempt).toDouble()

@JsExport
@JsName("isRetryableAssistantError")
fun jsRetryable(value: dynamic): Boolean = isRetryableAssistantError(messageOf(value))

private suspend fun await(value: dynamic): dynamic =
    if (value != null && jsTypeOf(value.then) == "function") value.unsafeCast<Promise<dynamic>>().await() else value

@JsExport
@JsName("retryAssistantCall")
fun jsRetryAssistantCall(produce: dynamic, policy: dynamic, native: dynamic, callbacks: dynamic = undefined): Promise<dynamic> =
    CoroutineScope(Dispatchers.Default).promise(start = CoroutineStart.UNDISPATCHED) {
        val signal = AbortSignal { native?.aborted == true }
        val cancel: () -> Unit = { signal.abort() }
        native?.addEventListener("abort", cancel)
        try {
            val reply = retryAssistantCall(retryPolicy(policy), signal, { event ->
                when (event) {
                    is RetryEvent.Scheduled -> if (callbacks?.onRetryScheduled != null) await(
                        callbacks.onRetryScheduled(event.attempt, event.maxAttempts, event.delayMs.toDouble(), event.error)
                    )
                    RetryEvent.AttemptStart -> if (callbacks?.onRetryAttemptStart != null) await(callbacks.onRetryAttemptStart())
                    is RetryEvent.Finished -> if (callbacks?.onRetryFinished != null) {
                        if (event.error == null) await(callbacks.onRetryFinished(event.success, event.attempt))
                        else await(callbacks.onRetryFinished(event.success, event.attempt, event.error))
                    }
                }
            }) { messageOf(await(produce())) }
            JSON.parse<dynamic>(reply.fields.toString())
        } finally {
            native?.removeEventListener("abort", cancel)
        }
    }
