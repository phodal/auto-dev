package cc.unitmesh.autodev.gateway

import io.ktor.sse.ServerSentEvent
import io.ktor.server.sse.ServerSSESession
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

const val DEFAULT_SSE_QUEUE_CAPACITY: Int = 64
private const val SSE_SEND_TIMEOUT_MILLIS = 1_000L

/**
 * Per-client SSE sink. Replay waits for queue space so a reading client is not
 * disconnected just because history is larger than the buffer. Live offers use
 * the bounded queue and treat a full queue as a slow client.
 */
class SseClientSink internal constructor(
    private val queue: Channel<ServerSentEvent>,
    private val onOverflow: () -> Unit,
) {
    suspend fun send(event: ServerSentEvent) {
        queue.send(event)
    }

    fun offer(event: ServerSentEvent): Boolean {
        val accepted = queue.trySend(event).isSuccess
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
    produce: suspend (SseClientSink) -> Unit,
) {
    require(capacity > 0) { "SSE queue capacity must be positive" }
    val queue = Channel<ServerSentEvent>(capacity)
    coroutineScope {
        var overflow = false
        val sink = SseClientSink(queue) { overflow = true }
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
                withTimeout(SSE_SEND_TIMEOUT_MILLIS) {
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
            try {
                withTimeout(200) {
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
        } finally {
            producer.cancel()
            queue.cancel()
        }
    }
}
