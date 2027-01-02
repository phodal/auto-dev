package cc.unitmesh.autodev.gateway

import io.ktor.sse.ServerSentEvent
import io.ktor.server.sse.ServerSSESession
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

const val DEFAULT_SSE_QUEUE_CAPACITY: Int = 64
const val SSE_LIVE_OFFER_TIMEOUT_MILLIS: Long = 2_000L
private const val SSE_SEND_TIMEOUT_MILLIS = 1_000L
private const val SSE_GAP_TIMEOUT_MILLIS = 5_000L

/**
 * Per-client SSE sink. Replay waits for queue space so a reading client is not
 * disconnected just because history is larger than the buffer. Live offers wait
 * with a timeout and only then treat the client as slow.
 */
class SseClientSink internal constructor(
    private val queue: Channel<ServerSentEvent>,
    private val onOverflow: () -> Unit,
    private val liveOfferTimeoutMillis: Long,
) {
    suspend fun send(event: ServerSentEvent) {
        queue.send(event)
    }

    suspend fun offer(event: ServerSentEvent): Boolean {
        if (queue.trySend(event).isSuccess) return true
        if ((event.data?.length ?: 0) > 8_000) {
            onOverflow()
            return false
        }
        val accepted = withTimeoutOrNull(liveOfferTimeoutMillis) {
            queue.send(event)
            true
        } ?: false
        if (!accepted) onOverflow()
        return accepted
    }
}

/**
 * Give one SSE client a bounded buffer. A slow reader fills only this queue.
 * Overflow emits an explicit gap and closes that client without touching others.
 */
class SseQueueOverflow : RuntimeException("SSE client queue overflowed")

suspend fun ServerSSESession.sendBounded(
    capacity: Int = DEFAULT_SSE_QUEUE_CAPACITY,
    authorized: suspend () -> Boolean = { true },
    produce: suspend (offer: suspend (ServerSentEvent) -> Boolean) -> Unit,
) {
    sendBoundedSink(capacity, authorized) { sink ->
        produce { event -> sink.offer(event) }
    }
}

suspend fun ServerSSESession.sendBoundedSink(
    capacity: Int = DEFAULT_SSE_QUEUE_CAPACITY,
    authorized: suspend () -> Boolean = { true },
    liveOfferTimeoutMillis: Long = SSE_LIVE_OFFER_TIMEOUT_MILLIS,
    produce: suspend (SseClientSink) -> Unit,
) {
    require(capacity > 0) { "SSE queue capacity must be positive" }
    require(liveOfferTimeoutMillis > 0) { "SSE live offer timeout must be positive" }
    val queue = Channel<ServerSentEvent>(capacity)
    coroutineScope {
        var overflow = false
        val sink = SseClientSink(queue, { overflow = true }, liveOfferTimeoutMillis)
        val producer = launch {
            try {
                produce(sink)
            } catch (_: SseQueueOverflow) {
                overflow = true
            } finally {
                queue.close()
            }
        }
        try {
            for (event in queue) {
                // A device can be revoked while a slow client still has events queued.
                if (!authorized()) return@coroutineScope
                withTimeout(SSE_SEND_TIMEOUT_MILLIS) { send(event) }
            }
            if (overflow && authorized()) {
                withTimeout(SSE_GAP_TIMEOUT_MILLIS) {
                    send(
                        ServerSentEvent(
                            data = """{"type":"resync","reason":"overflow"}""",
                            event = "gap",
                        )
                    )
                }
            }
        } catch (_: TimeoutCancellationException) {
            overflow = true
            if (authorized()) {
                try {
                    withTimeout(SSE_GAP_TIMEOUT_MILLIS) {
                        send(
                            ServerSentEvent(
                                data = """{"type":"resync","reason":"overflow"}""",
                                event = "gap",
                            )
                        )
                    }
                } catch (_: Exception) {
                    // The client is already gone; this connection still closes alone.
                }
            }
        } finally {
            producer.cancel()
            queue.cancel()
            if (overflow) {
                try {
                    withTimeout(1_000) { close() }
                } catch (_: Exception) {
                    // The stalled client may already be gone.
                }
            }
        }
    }
}
