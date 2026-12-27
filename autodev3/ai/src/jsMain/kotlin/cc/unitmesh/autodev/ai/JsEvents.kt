@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai

import cc.unitmesh.autodev.ai.provider.ServerSentEvent
import cc.unitmesh.autodev.ai.provider.SseDecoder
import kotlin.js.Promise
import kotlin.js.json
import kotlin.math.roundToInt

@JsExport
@JsName("SseDecoder")
class JsSseDecoder {
    private val decoder = SseDecoder()
    private fun export(events: List<ServerSentEvent>): dynamic = events.map {
        json("event" to it.event, "data" to it.data, "raw" to it.raw.toTypedArray())
    }.toTypedArray()

    fun push(bytes: dynamic): dynamic {
        val signed = js("new Int8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength)")
        return export(decoder.push(signed.unsafeCast<ByteArray>()))
    }

    fun end(): dynamic = export(decoder.end())
}

/** JS consumers can wait for a final result without draining the async iterator first. */
@JsExport
open class JsEventStream(
    private val complete: dynamic,
    private val extract: dynamic,
    private val timed: Boolean = false,
    private val explicitEnd: Boolean = false,
) {
    private val queue = ArrayDeque<dynamic>()
    private val pending = ArrayDeque<(dynamic, Boolean) -> Unit>()
    private var resolve: dynamic = null
    private var reject: dynamic = null
    private val result = Promise<dynamic> { accept, fail ->
        resolve = accept
        reject = fail
    }
    private var done = false
    private var failed = false
    private var failure: dynamic = null
    private val started = nowMs()
    private val tick: Double = js("performance.now()")

    fun push(event: dynamic) {
        if (done) return
        val last = complete(event) == true
        if (last) finish(extract(event))
        if (pending.isEmpty()) queue.addLast(event)
        else pending.removeFirst()(item(event), false)
        // Some provider adapters only push a terminal frame. Agent producers also call end().
        if (last && !explicitEnd) closeReaders()
    }

    private fun finish(value: dynamic) {
        // An earlier end() may have closed iteration without settling the result promise.
        if (value !== undefined) {
            if (!done && timed && value.durationMs === undefined && !(value.timestamp < started.toDouble())) {
                val current: Double = js("performance.now()")
                value.durationMs = (current - tick).roundToInt().coerceAtLeast(0)
            }
            resolve(value)
        }
        done = true
    }

    fun end(value: dynamic = undefined) {
        finish(value)
        closeReaders()
    }

    private fun closeReaders() {
        while (pending.isNotEmpty()) pending.removeFirst()(item(undefined, true), false)
    }

    /** A failed host callback rejects both pending reads and result(), after any queued events. */
    fun fail(error: dynamic) {
        if (done) return closeReaders()
        done = true
        failed = true
        failure = error
        reject(error)
        while (pending.isNotEmpty()) pending.removeFirst()(error, true)
    }

    fun result(): Promise<dynamic> = result
    private fun item(value: dynamic, finished: Boolean = false) = json("value" to value, "done" to finished)

    fun next(): Promise<dynamic> = Promise { accept, reject ->
        when {
            queue.isNotEmpty() -> accept(item(queue.removeFirst()))
            failed -> reject(failure)
            done -> accept(item(undefined, true))
            else -> pending.addLast { value, error -> if (error) reject(value) else accept(value) }
        }
    }
}
