package cc.unitmesh.autodev.coding.tools

data class Edit(val oldText: String, val newText: String)
data class TextReplacement(val matchIndex: Int, val matchLength: Int, val newText: String) {
    internal val end get() = matchIndex + matchLength
}
data class AppliedEdits(val baseContent: String, val newContent: String, val replacements: List<TextReplacement>)
data class BomText(val bom: String, val text: String)

fun splitBom(content: String): BomText =
    if (content.startsWith('\uFEFF')) BomText("\uFEFF", content.drop(1)) else BomText("", content)

fun normalizeToLF(text: String) = text.replace("\r\n", "\n").replace('\r', '\n')

/** Common Kotlin has no NFKC API. Callers with a Unicode normalizer can supply it before folding. */
fun normalizeForFuzzyMatch(text: String, nfkc: (String) -> String = { it }): String = buildString {
    for (ch in nfkc(text)) {
        if (ch == '\n') trimLineEnd()
        append(when (ch) {
            in '\u2018'..'\u201B' -> '\''
            in '\u201C'..'\u201F' -> '"'
            in '\u2010'..'\u2015', '\u2212' -> '-'
            '\u00A0', in '\u2002'..'\u200A', '\u202F', '\u205F', '\u3000' -> ' '
            in '\uFF01'..'\uFF5E' -> ch - 0xFEE0
            else -> ch
        })
    }
    trimLineEnd()
}

private fun StringBuilder.trimLineEnd() {
    while (isNotEmpty() && last() != '\n' && last().isWhitespace()) setLength(length - 1)
}

private fun String.occurrences(needle: String): Int {
    require(needle.isNotEmpty())
    var count = 0
    var at = indexOf(needle)
    while (at >= 0) {
        count++
        at = indexOf(needle, at + 1)
    }
    return count
}

fun applyEditsToNormalizedContent(
    normalizedContent: String, edits: List<Edit>, path: String, nfkc: (String) -> String = { it }
): AppliedEdits {
    require(edits.isNotEmpty()) { "Edit tool input is invalid. edits must contain at least one replacement." }
    val single = edits.size == 1
    val needles = edits.mapIndexed { i, edit ->
        require(edit.oldText.isNotEmpty()) {
            (if (single) "" else "edits[$i].") + "oldText must not be empty in $path."
        }
        normalizeToLF(edit.oldText)
    }
    val folded = normalizeForFuzzyMatch(normalizedContent, nfkc)
    val fuzzy = needles.any { it !in normalizedContent }
    val base = if (fuzzy) folded else normalizedContent
    val matches = needles.mapIndexed { i, original ->
        val key = normalizeForFuzzyMatch(original, nfkc)
        val needle = if (fuzzy && original !in base) key else original
        val start = if (needle.isEmpty()) -1 else base.indexOf(needle)
        require(start >= 0) {
            val target = if (single) "the exact text" else "edits[$i]"
            val label = if (single) "old text" else "oldText"
            "Could not find $target in $path. The $label must match exactly including all whitespace and newlines."
        }
        // Reject ambiguous matches even when only one spelling was exact.
        val count = if (key.isEmpty()) base.occurrences(needle) else folded.occurrences(key)
        require(count == 1) {
            val target = if (single) "the text" else "edits[$i]"
            val label = if (single) "The text" else "Each oldText"
            "Found $count occurrences of $target in $path. $label must be unique. Please provide more context to make it unique."
        }
        IndexedValue(i, TextReplacement(start, needle.length, normalizeToLF(edits[i].newText)))
    }.sortedBy { it.value.matchIndex }
    for (i in 1 until matches.size) {
        val a = matches[i - 1]
        val b = matches[i]
        require(a.value.end <= b.value.matchIndex) {
            "edits[${a.index}] and edits[${b.index}] overlap in $path. Merge them into one edit or target disjoint regions."
        }
    }
    val spans = matches.map { it.value }
    val replacements = if (fuzzy) widenToLines(normalizedContent, base, spans) else spans
    val result = splice(normalizedContent, replacements)
    require(result != normalizedContent) {
        "No changes made to $path. The " + (if (single) "replacement" else "replacements") + " produced identical content."
    }
    return AppliedEdits(normalizedContent, result, replacements)
}

private fun splice(text: String, edits: List<TextReplacement>, from: Int = 0, to: Int = text.length) = buildString {
    var cursor = from
    for (edit in edits) {
        appendRange(text, cursor, edit.matchIndex)
        append(edit.newText)
        cursor = edit.end
    }
    appendRange(text, cursor, to)
}

// Offsets in the folded view can shift. Map touched lines back by ordinal, never by their text.
private fun widenToLines(original: String, folded: String, edits: List<TextReplacement>): List<TextReplacement> {
    val before = lineStarts(original)
    val after = lineStarts(folded)
    require(before.size == after.size) { "Normalization changed the line count." }
    fun lineAt(offset: Int) = after.asList().binarySearch(offset).let { if (it < 0) -it - 2 else it }
    val result = mutableListOf<TextReplacement>()
    var i = 0
    while (i < edits.size) {
        val first = lineAt(edits[i].matchIndex)
        var last = lineAt(edits[i].end - 1)
        var next = i + 1
        while (next < edits.size && edits[next].matchIndex < after[last + 1]) {
            last = lineAt(edits[next++].end - 1)
        }
        val text = splice(folded, edits.subList(i, next), after[first], after[last + 1])
        result.add(TextReplacement(before[first], before[last + 1] - before[first], text))
        i = next
    }
    return result
}

/** Input offsets are sorted, disjoint UTF-16 ranges in the LF-normalized view, without BOM. */
fun applyReplacementsToOriginal(originalContent: String, replacements: List<TextReplacement>): String = buildString {
    var extra = 0
    var crlf = originalContent.indexOf("\r\n")
    fun position(offset: Int): Int {
        while (crlf >= 0 && crlf - extra < offset) {
            extra++
            crlf = originalContent.indexOf("\r\n", crlf + 2)
        }
        return offset + extra
    }
    fun push(part: String) {
        // Preserve both breaks if a splice places a lone CR next to an LF.
        if (lastOrNull() == '\r' && part.startsWith('\n')) append('\n')
        append(part)
    }
    var cursor = 0
    for (edit in replacements) {
        val start = position(edit.matchIndex)
        push(originalContent.substring(cursor, start))
        val lf = originalContent.indexOf('\n', start).takeIf { it >= 0 } ?: originalContent.lastIndexOf('\n', start)
        val ending = when {
            lf < 0 && '\r' in originalContent -> "\r"
            lf > 0 && originalContent[lf - 1] == '\r' -> "\r\n"
            else -> "\n"
        }
        push(edit.newText.replace("\n", ending))
        cursor = position(edit.end)
    }
    push(originalContent.substring(cursor))
}
