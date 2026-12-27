package cc.unitmesh.autodev.coding.tools

data class EditDiff(val diff: String, val patch: String, val firstChangedLine: Int?)

// Includes an exclusive sentinel. Keep offsets instead of allocating strings for every unchanged line.
internal fun lineStarts(text: String): IntArray {
    val lines = text.count { it == '\n' } + if (text.isEmpty() || text.endsWith('\n')) 0 else 1
    val starts = IntArray(lines + 1)
    var index = 0
    for (i in text.indices) if (text[i] == '\n') starts[++index] = i + 1
    starts[lines] = text.length
    return starts
}

private class Lines(val text: String) {
    val starts = lineStarts(text)
    val size = starts.lastIndex
    val width = (size + if (text.endsWith('\n')) 1 else 0).toString().length
    operator fun get(i: Int) = text.substring(starts[i], starts[i + 1])
    fun lineAt(offset: Int) = starts.asList().binarySearch(offset).let { if (it < 0) -it - 2 else it }
    fun same(i: Int, other: Lines, j: Int): Boolean {
        val length = starts[i + 1] - starts[i]
        return length == other.starts[j + 1] - other.starts[j] &&
            text.regionMatches(starts[i], other.text, other.starts[j], length)
    }
}

private data class Change(val old: Int, val new: Int, val removed: Int, val added: Int)

/** Skip whole untouched lines between known replacements. Trim common edges within each changed region. */
private fun changes(old: Lines, new: Lines, edits: List<TextReplacement>): List<Change> {
    val changes = mutableListOf<Change>()
    fun record(startA: Int, startB: Int, endA: Int, endB: Int) {
        if (startA == endA && startB == endB) return
        val previous = changes.lastOrNull()
        if (previous != null && previous.old + previous.removed == startA) {
            changes[changes.lastIndex] = Change(previous.old, previous.new, endA - previous.old, endB - previous.new)
        } else changes.add(Change(startA, startB, endA - startA, endB - startB))
    }
    var a = 0
    var b = 0
    fun region(endA: Int, endB: Int) {
        while (a < endA && b < endB && old.same(a, new, b)) {
            a++
            b++
        }
        var x = endA
        var y = endB
        while (x > a && y > b && old.same(x - 1, new, y - 1)) {
            x--
            y--
        }
        // Bound the LCS table for large rewrites. One larger change is still an applicable patch.
        if (x > a && y > b && (x - a).toLong() * (y - b) <= 100_000) {
            val width = y - b + 1
            val table = IntArray((x - a + 1) * width)
            fun at(i: Int, j: Int) = (x - i) * width + y - j
            for (i in x - 1 downTo a) for (j in y - 1 downTo b) {
                val k = at(i, j)
                table[k] = if (old.same(i, new, j)) 1 + table[k - width - 1]
                    else maxOf(table[k - width], table[k - 1])
            }
            while (a < x && b < y) {
                val startA = a
                val startB = b
                while (a < x && b < y && !old.same(a, new, b)) {
                    if (table[at(a + 1, b)] >= table[at(a, b + 1)]) a++ else b++
                }
                if (a == x || b == y) {
                    a = startA
                    b = startB
                    break
                }
                record(startA, startB, a, b)
                a++
                b++
            }
        }
        record(a, b, x, y)
        a = endA
        b = endB
    }

    var delta = 0
    for ((index, edit) in edits.withIndex()) {
        val next = edits.getOrNull(index + 1)
        delta += edit.newText.length - edit.matchLength
        if (next == null) break
        // An LF in the unchanged gap synchronizes the line boundaries in both views.
        val line = old.lineAt(edit.end) + 1
        if (line < old.size && old.starts[line] <= next.matchIndex) {
            region(line, new.lineAt(old.starts[line] + delta))
        }
    }
    region(old.size, new.size)
    return changes
}

fun generateEditDiff(
    path: String, baseContent: String, newContent: String,
    replacements: List<TextReplacement> = emptyList(), contextLines: Int = 4
): EditDiff {
    require(contextLines >= 0)
    val old = Lines(baseContent)
    val new = Lines(newContent)
    val width = maxOf(old.width, new.width)
    val changes = changes(old, new, replacements)
    val display = StringBuilder()
    val file = path.replace("\n", "\\n").replace("\r", "\\r")
    val patch = StringBuilder("--- $file\n+++ $file\n")
    fun skip() { display.append(" ".repeat(width + 2)).append("...\n") }
    fun emit(prefix: Char, lines: Lines, i: Int) {
        val text = lines[i]
        display.append(prefix).append((i + 1).toString().padStart(width)).append(' ').append(text.removeSuffix("\n")).append('\n')
        patch.append(prefix).append(text)
        if (!text.endsWith('\n')) patch.append("\n\\ No newline at end of file\n")
    }
    fun range(start: Int, end: Int) = "${if (start == end) start else start + 1},${end - start}"
    var index = 0
    var cursor = 0
    while (index < changes.size) {
        val first = changes[index]
        var last = first
        var next = index + 1
        while (next < changes.size && changes[next].old - last.old - last.removed <= 2L * contextLines) {
            last = changes[next++]
        }
        val before = minOf(contextLines, first.old)
        val after = minOf(contextLines, old.size - last.old - last.removed)
        val start = first.old - before
        val end = last.old + last.removed + after
        val newRange = range(first.new - before, last.new + last.added + after)
        patch.append("@@ -${range(start, end)} +$newRange @@\n")
        if (cursor < start) skip()
        cursor = start
        while (index < next) {
            val change = changes[index++]
            while (cursor < change.old) emit(' ', old, cursor++)
            repeat(change.removed) { emit('-', old, cursor++) }
            repeat(change.added) { emit('+', new, change.new + it) }
        }
        while (cursor < end) emit(' ', old, cursor++)
    }
    if (changes.isNotEmpty() && cursor < old.size) skip()
    return EditDiff(display.toString().removeSuffix("\n"), patch.toString(), changes.firstOrNull()?.new?.plus(1))
}
