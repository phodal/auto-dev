package cc.unitmesh.autodev.coding.nodefiles

import cc.unitmesh.autodev.coding.tools.*
import kotlin.js.json

private data class Selection(val total: Int, val firstBytes: Int, val cut: TruncationResult)

private class TextWindow(private val start: Int, private val end: Int, private val byteLength: dynamic) {
    private val prefix = StringBuilder()
    private var line = 0
    private var firstBytes = 0
    private var bytes = 0
    private var breaks = 0
    private var endsWithBreak = false

    fun accept(text: String) {
        var at = 0
        while (at < text.length) {
            val newline = text.indexOf('\n', at)
            val lineEnd = if (newline < 0) text.length else newline
            if (line in start until end) {
                val includeBreak = newline >= 0 && line + 1 < end
                val stop = if (includeBreak) lineEnd + 1 else lineEnd
                val size: Int = byteLength(text.substring(at, stop))
                bytes += size
                if (line == start) firstBytes += size - (if (includeBreak) 1 else 0)
                if (includeBreak) breaks++
                if (stop > at) endsWithBreak = includeBreak
                // One unit past the cap and one more for a trailing LF ignored by truncateHead.
                val room = DEFAULT_MAX_BYTES + 2 - prefix.length
                if (room > 0) prefix.appendRange(text, at, minOf(stop, at + room))
            }
            if (newline < 0) return
            line++
            at = newline + 1
        }
    }

    fun finish(): Selection {
        val lines = breaks + if (bytes == 0 || endsWithBreak) 0 else 1
        val cut = truncateHead(prefix.toString()).copy(totalLines = lines, totalBytes = bytes)
        return Selection(line + 1, firstBytes, cut)
    }
}

private fun iteratorOf(chunks: dynamic): dynamic = js("chunks[Symbol.asyncIterator]()")

private suspend fun Workspace.stream(chunks: dynamic, signal: dynamic, window: TextWindow) {
    val decoder = node.host.decoder(false)
    val options = json("stream" to true)
    val iterator = iteratorOf(chunks)
    try {
        while (true) {
            checkAbort(signal)
            val next = awaitNode(iterator.next())
            checkAbort(signal)
            if (next.done == true) break
            window.accept(decoder.decode(next.value, options))
        }
        window.accept(decoder.decode())
    } finally {
        if (iterator["return"] != null) awaitNode(iterator["return"]())
    }
}

private suspend fun Workspace.select(
    file: Candidate, start: Double, limit: Double?, signal: dynamic
): Selection {
    val target = checked(file)
    val end = start + (limit ?: Double.POSITIVE_INFINITY)
    if ((ops != null && ops.createReadStream == null) || start % 1 != 0.0 ||
        (limit != null && (limit < 0 || limit % 1 != 0.0))) {
        // Preserve JavaScript slice semantics for fractional and negative ranges.
        val buffer = awaitNode(if (ops == null) fs.promises.readFile(target) else ops.readFile(target))
        checkAbort(signal)
        val lines = node.host.decoder(false).decode(buffer).split("\n")
        val selected: String = lines.slice(start, end).join("\n")
        return Selection(lines.length, selected.substringBefore('\n').utf8Size(), truncateHead(selected))
    }
    val window = TextWindow(start.toInt(), end.toInt(), node.host.byteLength)
    if (ops != null) {
        stream(ops.createReadStream(target, json("signal" to signal)), signal, window)
    } else {
        val handle = awaitNode(node.host.open(target, "r"))
        try {
            checkAbort(signal)
            val stat = awaitNode(handle.stat())
            checkAbort(signal)
            check(stat.isDirectory() != true) { "EISDIR: cannot read directory " + file.shown }
            val options: dynamic = json("autoClose" to false)
            if (stat.isFile() == true && stat.size > 0) options.end = stat.size - 1
            stream(handle.createReadStream(options), signal, window)
        } finally {
            awaitNode(handle.close())
        }
    }
    return window.finish()
}

internal suspend fun Workspace.read(files: List<Candidate>, input: dynamic, signal: dynamic): dynamic {
    val start = maxOf(0.0, ((input.offset as? Double) ?: 1.0) - 1)
    val limit = input.limit as? Double
    val file = lookup(files, signal, edit = false)
    val (total, firstBytes, cut) = select(file, start, limit, signal)
    checkAbort(signal)
    require(start < total) { "Offset " + input.offset + " is beyond end of file ($total lines total)" }
    val from = start + 1
    val size = formatSize(DEFAULT_MAX_BYTES)
    val output = when {
        cut.firstLineExceedsLimit ->
            "[Line $from is " + formatSize(firstBytes) + ", exceeds $size limit. " +
                "Use bash: sed -n '" + from + "p' " + file.shown + " | head -c $DEFAULT_MAX_BYTES]"
        cut.truncated -> {
            val last = start + cut.outputLines
            val note = if (cut.truncatedBy == "bytes") " ($size limit)" else ""
            cut.content + "\n\n[Showing lines $from-$last of $total$note. Use offset=" + (last + 1) + " to continue.]"
        }
        limit != null && start + limit < total -> {
            val last = start + limit
            cut.content + "\n\n[" + (total - last) + " more lines in file. Use offset=" + (last + 1) + " to continue.]"
        }
        else -> cut.content
    }
    val details: dynamic = if (cut.truncated) json("truncation" to JSON.parse<dynamic>(cut.toJson().toString())) else undefined
    val result = fileResult(output, details)
    result.structuredContent = output
    return result
}
