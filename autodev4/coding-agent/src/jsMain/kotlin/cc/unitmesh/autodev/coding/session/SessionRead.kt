@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.session

import kotlin.js.json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val HEADER_LIMIT = 1024 * 1024
private fun byteBuffer(length: Int): dynamic = js("new Uint8Array(length)")

/** Shared by full reads, bounded discovery and asynchronous listing. */
internal class SessionLines(
    size: Int,
    private val headerOnly: Boolean = false,
    private val consume: (JsonObject) -> Unit,
) {
    val buffer: dynamic = byteBuffer(size)
    private val decoder = js("new TextDecoder()")
    private val streaming = json("stream" to true)
    private var pending = ""
    private var skipping = false
    var header: JsonObject? = null
        private set

    private fun line(text: String): Boolean {
        // kotlinx.serialization can treat an unquoted token as a primitive. Only a
        // successfully parsed JSON value should end the search for a header.
        if (text.trimStart().firstOrNull() != '{') {
            if (header != null || text.isBlank()) return true
            return try {
                JSON.parse<dynamic>(text)
                false
            } catch (_: dynamic) {
                true
            }
        }
        val value = parseSessionLine(text) ?: return true
        if (header == null) {
            if (value.type != "session" || (value["id"] as? JsonPrimitive)?.isString != true) return false
            header = value
            if (headerOnly) return false
        }
        consume(value)
        return true
    }

    fun read(count: Int): Boolean {
        val text = decoder.decode(buffer.subarray(0, count), streaming) as String
        var start = 0
        while (true) {
            val end = text.indexOf('\n', start)
            if (end < 0) break
            if (!skipping && !line(pending + text.substring(start, end))) return false
            skipping = false
            pending = ""
            start = end + 1
        }
        if (!skipping) {
            val tail = text.substring(start)
            // A non-object after the header can be discarded even if it spans many reads.
            if (header != null && pending.isEmpty()) {
                val first = tail.trimStart().firstOrNull()
                skipping = first != null && first != '{'
            }
            if (!skipping) pending += tail
        }
        return true
    }

    /** True when the last physical line needs a separator before the next append. */
    fun finish(): Boolean {
        if (skipping) return true
        pending += decoder.decode() as String
        if (pending.isEmpty()) return false
        line(pending)
        return header != null
    }
}

internal fun readSession(path: String, headerOnly: Boolean = false, repair: Boolean = false): List<JsonObject> {
    val fs = host()
    if (fs.existsSync(path) != true) return emptyList()
    val entries = mutableListOf<JsonObject>()
    val size = if (headerOnly) 4096 else 1024 * 1024
    val lines = SessionLines(size, headerOnly) { entries.add(it) }
    var remaining = HEADER_LIMIT
    val fd = fs.openSync(path, "r")
    try {
        while (true) {
            // One extra byte distinguishes an exact-limit final record from a truncated header.
            val limit = if (headerOnly) minOf(size, remaining + 1) else size
            val count = fs.readSync(fd, lines.buffer, 0, limit, null) as Int
            if (count == 0) {
                if (lines.finish() && repair) fs.appendFileSync(path, "\n")
                break
            }
            if (headerOnly && count > remaining) {
                if (remaining > 0) lines.read(remaining)
                break
            }
            if (!lines.read(count)) break
            if (headerOnly) remaining -= count
        }
    } finally {
        fs.closeSync(fd)
    }
    return if (headerOnly) listOfNotNull(lines.header) else entries
}

@JsExport
fun jsLoadEntriesFromFile(path: String): dynamic = readSession(resolvePath(path), repair = true).jsArray()
