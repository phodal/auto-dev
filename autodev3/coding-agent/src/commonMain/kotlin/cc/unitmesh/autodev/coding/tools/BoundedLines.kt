package cc.unitmesh.autodev.coding.tools

/** Keep formatted search rows only through the first line past the byte cap. */
internal class BoundedLines(private val maxBytes: Int = DEFAULT_MAX_BYTES) {
    private val stored = ArrayList<String>()
    var totalLines: Int = 0
        private set
    var totalBytes: Int = 0
        private set
    val storedCount: Int get() = stored.size

    fun add(line: String) {
        // Pi stores a row while the joined size so far is still within the cap.
        if (totalBytes <= maxBytes) stored.add(line)
        if (totalLines > 0) totalBytes += 1
        totalBytes += line.utf8Size()
        totalLines++
    }

    fun truncation(): TruncationResult {
        val cut = truncateHead(stored.joinToString("\n"), maxLines = Int.MAX_VALUE, maxBytes = maxBytes)
        return if (cut.totalLines == totalLines && cut.totalBytes == totalBytes) cut
        else cut.copy(totalLines = totalLines, totalBytes = totalBytes)
    }
}

internal fun boundedLines(lines: Iterable<String>): BoundedLines {
    val output = BoundedLines()
    for (line in lines) output.add(line)
    return output
}
