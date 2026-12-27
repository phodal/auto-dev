package cc.unitmesh.autodev.coding.tools

import kotlinx.serialization.json.*

const val DEFAULT_MAX_LINES = 2000
const val DEFAULT_MAX_BYTES = 50 * 1024
const val GREP_MAX_LINE_LENGTH = 500

data class TruncationResult(
    val content: String,
    val truncatedBy: String?,
    val totalLines: Int,
    val totalBytes: Int,
    val outputLines: Int,
    val lastLinePartial: Boolean,
    val firstLineExceedsLimit: Boolean,
    val maxLines: Int,
    val maxBytes: Int
) {
    val truncated get() = truncatedBy != null
    val outputBytes = content.utf8Size()

    internal fun toJson(reportedMaxLines: Long = maxLines.toLong()) = buildJsonObject {
        put("content", content)
        put("truncated", truncated)
        put("truncatedBy", JsonPrimitive(truncatedBy))
        put("totalLines", totalLines)
        put("totalBytes", totalBytes)
        put("outputLines", outputLines)
        put("outputBytes", outputBytes)
        put("lastLinePartial", lastLinePartial)
        put("firstLineExceedsLimit", firstLineExceedsLimit)
        put("maxLines", reportedMaxLines)
        put("maxBytes", maxBytes)
    }
}

internal fun String.utf8Size() = encodeToByteArray().size

fun formatSize(bytes: Int): String {
    if (bytes < 1024) return "${bytes}B"
    val unit = if (bytes < 1024 * 1024) 1024 else 1024 * 1024
    val tenths = (bytes * 10L + unit / 2) / unit
    return "${tenths / 10}.${tenths % 10}" + if (unit == 1024) "KB" else "MB"
}

private fun String.splitsPair(at: Int) =
    at > 0 && at < length && this[at - 1].isHighSurrogate() && this[at].isLowSurrogate()

fun sliceHead(text: String, maxUnits: Int): String {
    val end = maxUnits.coerceIn(0, text.length)
    return text.take(if (text.splitsPair(end)) end - 1 else end)
}

fun sliceTail(text: String, maxUnits: Int): String {
    val start = text.length - maxUnits.coerceIn(0, text.length)
    return text.drop(if (text.splitsPair(start)) start + 1 else start)
}

data class TruncatedLine(val text: String, val wasTruncated: Boolean)

fun truncateLine(line: String, maxChars: Int = GREP_MAX_LINE_LENGTH) =
    if (line.length <= maxChars) TruncatedLine(line, false)
    else TruncatedLine(sliceHead(line, maxChars) + "... [truncated]", true)

fun truncateHead(content: String, maxLines: Int = DEFAULT_MAX_LINES, maxBytes: Int = DEFAULT_MAX_BYTES) =
    truncate(content, maxLines, maxBytes, tail = false)

fun truncateTail(content: String, maxLines: Int = DEFAULT_MAX_LINES, maxBytes: Int = DEFAULT_MAX_BYTES) =
    truncate(content, maxLines, maxBytes, tail = true)

internal fun ByteArray.boundary(index: Int, step: Int): Int {
    var i = index
    while (i in indices && (this[i].toInt() and 0xc0) == 0x80) i += step
    return i
}

private fun truncate(text: String, maxLines: Int, maxBytes: Int, tail: Boolean): TruncationResult {
    require(maxLines >= 0 && maxBytes >= 0)
    val bytes = text.utf8Size()
    val lines = text.count { it == '\n' } + if (text.isEmpty() || text.endsWith('\n')) 0 else 1
    if (lines <= maxLines && bytes <= maxBytes) {
        return TruncationResult(text, null, lines, bytes, lines, false, false, maxLines, maxBytes)
    }

    // Only materialize the lines that can be shown. A final LF is not an extra blank line.
    val kept = ArrayList<String>()
    var cursor = when {
        !tail -> 0
        text.endsWith('\n') -> text.lastIndex
        else -> text.length
    }
    var remaining = maxBytes
    var by = "lines"
    var partial = false
    var oversized = !tail && maxLines == 0 && text.substringBefore('\n').utf8Size() > maxBytes
    while (kept.size < lines && kept.size < maxLines) {
        val start = if (tail && cursor > 0) text.lastIndexOf('\n', cursor - 1) + 1 else cursor
        val end = if (tail) cursor else text.indexOf('\n', start).let { if (it < 0) text.length else it }
        val line = text.substring(start, end)
        val encoded = line.encodeToByteArray()
        if (encoded.size > remaining) {
            by = "bytes"
            oversized = !tail && kept.isEmpty()
            if (tail && (kept.isEmpty() || (remaining > 0 && line.isNotBlank() && kept.all { it.isBlank() }))) {
                kept.add(encoded.decodeToString(encoded.boundary(encoded.size - remaining, 1)))
                partial = true
            }
            break
        }
        kept.add(line)
        remaining -= encoded.size + 1
        cursor = if (tail) start - 1 else end + 1
    }
    if (oversized) by = "bytes" else if (kept.size >= maxLines) by = "lines"
    if (tail) kept.reverse()
    return TruncationResult(kept.joinToString("\n"), by, lines, bytes, kept.size, partial, oversized, maxLines, maxBytes)
}
