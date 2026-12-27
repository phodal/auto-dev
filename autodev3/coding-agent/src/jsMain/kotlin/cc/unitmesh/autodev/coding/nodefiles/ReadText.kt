package cc.unitmesh.autodev.coding.nodefiles

import cc.unitmesh.autodev.coding.tools.*
import kotlin.js.json

private const val READ_CHUNK_BYTES = 64 * 1024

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
            val next = awaitSignal(signal, iterator.next())
            if (next.done == true) break
            window.accept(decoder.decode(next.value, options))
        }
        window.accept(decoder.decode())
    } finally {
        if (iterator["return"] != null) awaitNode(iterator["return"]())
    }
}

private fun jsByteArray(buffer: dynamic): ByteArray {
    val size = incomingLength(buffer)
    return ByteArray(size) { index -> ((buffer[index] as Number).toInt() and 0xff).toByte() }
}

private fun concatChunks(chunks: ArrayList<dynamic>, total: Int): dynamic {
    val out = js("new Uint8Array(total)")
    var offset = 0
    for (chunk in chunks) {
        out.set(chunk, offset)
        offset += incomingLength(chunk)
    }
    return out
}

private fun rejectOversizedImage(shown: String) {
    error("Image exceeds 16MiB limit: $shown")
}

private fun rejectIfOversized(buffer: dynamic, shown: String) {
    if (incomingLength(buffer) > MAX_READ_IMAGE_BYTES) rejectOversizedImage(shown)
}

// Read from one handle. cap < 0 means unbounded text; otherwise stop after cap+1 bytes.
private suspend fun readHandle(handle: dynamic, signal: dynamic, cap: Int, shown: String): dynamic {
    val chunks = ArrayList<dynamic>()
    var total = 0
    var position = 0
    val extra = if (cap >= 0) 1 else 0
    while (cap < 0 || total < cap + extra) {
        val room = if (cap < 0) READ_CHUNK_BYTES else minOf(READ_CHUNK_BYTES, cap + extra - total)
        val tmp = js("new Uint8Array(room)")
        val result = awaitSignal(signal, handle.read(tmp, 0, room, position))
        val n = (result.bytesRead as Number).toInt()
        if (n <= 0) break
        chunks.add(if (n == room) tmp else tmp.subarray(0, n))
        total += n
        position += n
    }
    if (cap >= 0 && total > cap) rejectOversizedImage(shown)
    return concatChunks(chunks, total)
}

private suspend fun sniffHandle(handle: dynamic, signal: dynamic): String? {
    val buf = js("new Uint8Array(4100)")
    val result = awaitSignal(signal, handle.read(buf, 0, IMAGE_SNIFF_BYTES, 0))
    val n = (result.bytesRead as Number).toInt()
    return detectSupportedImageMimeType(ByteArray(n) { i -> ((buf[i] as Number).toInt() and 0xff).toByte() })
}

private fun streamOptions(stat: dynamic): dynamic {
    val options: dynamic = json("autoClose" to false, "start" to 0)
    if (stat.isFile() == true && stat.size > 0) options.end = stat.size - 1
    return options
}

private suspend fun Workspace.select(
    file: Candidate, start: Double, limit: Double?, signal: dynamic,
    handle: dynamic = null, stat: dynamic = null
): Selection {
    val target = checked(file)
    val end = start + (limit ?: Double.POSITIVE_INFINITY)
    if ((ops != null && ops.createReadStream == null) || start % 1 != 0.0 ||
        (limit != null && (limit < 0 || limit % 1 != 0.0))) {
        // Preserve JavaScript slice semantics for fractional and negative ranges.
        val buffer = when {
            ops != null -> awaitSignal(signal, ops.readFile(target))
            handle != null -> readHandle(handle, signal, -1, file.shown)
            else -> {
                val opened = awaitNode(node.host.open(target, "r"))
                try {
                    checkAbort(signal)
                    readHandle(opened, signal, -1, file.shown)
                } finally {
                    awaitNode(opened.close())
                }
            }
        }
        val lines = node.host.decoder(false).decode(buffer).split("\n")
        val selected: String = lines.slice(start, end).join("\n")
        return Selection(lines.length, selected.substringBefore('\n').utf8Size(), truncateHead(selected))
    }
    val window = TextWindow(start.toInt(), end.toInt(), node.host.byteLength)
    if (ops != null) {
        stream(ops.createReadStream(target, json("signal" to signal)), signal, window)
    } else if (handle != null) {
        stream(handle.createReadStream(streamOptions(stat)), signal, window)
    } else {
        val opened = awaitNode(node.host.open(target, "r"))
        try {
            checkAbort(signal)
            val info = awaitSignal(signal, opened.stat())
            check(info.isDirectory() != true) { "EISDIR: cannot read directory " + file.shown }
            stream(opened.createReadStream(streamOptions(info)), signal, window)
        } finally {
            awaitNode(opened.close())
        }
    }
    return window.finish()
}

private suspend fun Workspace.imageMime(file: Candidate, signal: dynamic): String? {
    val target = checked(file)
    if (ops.detectImageMimeType == null) return null
    val mime = awaitSignal(signal, ops.detectImageMimeType(target)) as? String
    return mime?.takeIf { it.isNotEmpty() }
}

private fun unsupportedImageModel(context: dynamic): dynamic {
    val model = context?.model ?: return undefined
    val input = model.input ?: return undefined
    val size = (input.length as? Number)?.toInt() ?: return undefined
    for (i in 0 until size) if (input[i] == "image") return undefined
    return json("imageUnsupportedByModel" to model.id)
}

private fun imageResult(
    file: Candidate, mime: String, buffer: dynamic, context: dynamic, autoResize: Boolean
): dynamic {
    rejectIfOversized(buffer, file.shown)
    val processed = processReadImage(jsByteArray(buffer), mime, autoResize)
    val note = readImageNote(file.shown, mime, processed)
    val content = if (processed.ok) arrayOf(
        json("type" to "text", "text" to note),
        json("type" to "image", "data" to processed.data, "mimeType" to processed.mimeType)
    ) else arrayOf(json("type" to "text", "text" to note))
    val result: dynamic = json("content" to content, "details" to unsupportedImageModel(context))
    result.structuredContent = if (processed.ok) {
        json("type" to "image", "data" to processed.data, "mimeType" to processed.mimeType, "note" to note)
    } else note
    return result
}

private suspend fun Workspace.readRemoteImage(
    file: Candidate, mime: String, signal: dynamic, context: dynamic, autoResize: Boolean
): dynamic {
    val target = checked(file)
    val buffer = awaitSignal(signal, ops.readFile(target))
    return imageResult(file, mime, buffer, context, autoResize)
}

private suspend fun Workspace.finishText(
    file: Candidate, input: dynamic, start: Double, limit: Double?, signal: dynamic,
    handle: dynamic = null, stat: dynamic = null
): dynamic {
    val (total, firstBytes, cut) = select(file, start, limit, signal, handle, stat)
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

internal suspend fun Workspace.read(
    files: List<Candidate>, input: dynamic, signal: dynamic, context: dynamic = undefined, autoResize: Boolean = true
): dynamic {
    val start = maxOf(0.0, ((input.offset as? Double) ?: 1.0) - 1)
    val limit = input.limit as? Double
    val file = lookup(files, signal, edit = false)
    if (ops != null) {
        val mime = imageMime(file, signal)
        if (mime != null) return readRemoteImage(file, mime, signal, context, autoResize)
        return finishText(file, input, start, limit, signal)
    }
    val target = checked(file)
    val handle = awaitNode(node.host.open(target, "r"))
    try {
        checkAbort(signal)
        val stat = awaitSignal(signal, handle.stat())
        check(stat.isDirectory() != true) { "EISDIR: cannot read directory " + file.shown }
        val mime = sniffHandle(handle, signal)
        if (mime != null) {
            checked(file)
            val size = (stat.size as Number).toDouble()
            if (stat.isFile() == true && size > MAX_READ_IMAGE_BYTES) rejectOversizedImage(file.shown)
            val buffer = readHandle(handle, signal, MAX_READ_IMAGE_BYTES, file.shown)
            return imageResult(file, mime, buffer, context, autoResize)
        }
        return finishText(file, input, start, limit, signal, handle, stat)
    } finally {
        awaitNode(handle.close())
    }
}
