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
open class JsEventStream(private val complete: dynamic, private val extract: dynamic, private val timed: Boolean = false) {
    private val queue = ArrayDeque<dynamic>()
    private val pending = ArrayDeque<(dynamic) -> Unit>()
    private var resolve: dynamic = null
    private val result = Promise<dynamic> { accept, _ -> resolve = accept }
    private var done = false
    private val started = nowMs()
    private val tick: Double = js("performance.now()")

    fun push(event: dynamic) {
        if (done) return
        val last = complete(event) == true
        val value = if (last) extract(event) else undefined
        if (pending.isEmpty()) queue.addLast(event)
        else pending.removeFirst()(item(event))
        if (last) end(value)
    }

    fun end(value: dynamic = undefined) {
        if (done) return
        done = true
        if (value !== undefined) {
            if (timed && value.durationMs === undefined && value.timestamp >= started.toDouble()) {
                val current: Double = js("performance.now()")
                value.durationMs = (current - tick).roundToInt().coerceAtLeast(0)
            }
            resolve(value)
        }
        while (pending.isNotEmpty()) pending.removeFirst()(item(undefined, true))
    }

    fun result(): Promise<dynamic> = result
    private fun item(value: dynamic, finished: Boolean = false) = json("value" to value, "done" to finished)

    fun next(): Promise<dynamic> = Promise { accept, _ ->
        when {
            queue.isNotEmpty() -> accept(item(queue.removeFirst()))
            done -> accept(item(undefined, true))
            else -> pending.addLast(accept)
        }
    }
}
