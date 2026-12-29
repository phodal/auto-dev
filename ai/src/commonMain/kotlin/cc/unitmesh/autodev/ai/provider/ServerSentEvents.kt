package cc.unitmesh.autodev.ai.provider

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile

data class ServerSentEvent(val event: String?, val data: String, val raw: List<String>)

/** Split before decoding UTF-8 so each byte is scanned once, including split CRLF and Unicode. */
class SseDecoder(private val strictUtf8: Boolean = false) {
    private var bytes = ByteArray(1024)
    private var byteCount = 0
    private var first = true
    private var afterCr = false
    private var event: String? = null
    private val data = mutableListOf<String>()
    private val raw = mutableListOf<String>()

    fun push(chunk: ByteArray): List<ServerSentEvent> = buildList {
        for (byte in chunk) {
            val cr = byte == 13.toByte()
            val lf = byte == 10.toByte()
            if (cr || lf) {
                if (!(afterCr && lf)) line()?.let(::add)
            } else {
                if (byteCount == bytes.size) bytes = bytes.copyOf(byteCount * 2)
                bytes[byteCount++] = byte
            }
            afterCr = cr
        }
    }

    fun end(): List<ServerSentEvent> = buildList {
        if (byteCount > 0) line()?.let(::add)
        dispatch()?.let(::add)
        afterCr = false
        first = true
    }

    private fun line(): ServerSentEvent? {
        val line = bytes.decodeToString(0, byteCount, throwOnInvalidSequence = strictUtf8)
        val text = if (first) line.removePrefix("\uFEFF") else line
        first = false
        byteCount = 0
        if (text.isEmpty()) return dispatch()
        raw.add(text)
        when (text.substringBefore(':')) {
            "event" -> event = text.substringAfter(':', "").removePrefix(" ")
            "data" -> data.add(text.substringAfter(':', "").removePrefix(" "))
        }
        return null
    }

    private fun dispatch(): ServerSentEvent? {
        val result = if (event.isNullOrEmpty() && data.isEmpty()) null
            else ServerSentEvent(event, data.joinToString("\n"), raw.toList())
        event = null
        data.clear()
        raw.clear()
        return result
    }
}

internal suspend fun Flow<ByteArray>.readEvents(onData: suspend (String) -> Unit) {
    val decoder = SseDecoder(strictUtf8 = true)
    suspend fun dispatch(events: List<ServerSentEvent>): Boolean {
        for (event in events) {
            check(event.event != "error")
            if (event.data.trim() == "[DONE]") return false
            if (event.data.isNotEmpty()) onData(event.data)
        }
        return true
    }
    var reading = true
    takeWhile { chunk -> dispatch(decoder.push(chunk)).also { reading = it } }.collect()
    if (reading) dispatch(decoder.end())
}
