package cc.unitmesh.autodev.context

private val LATIN_STOP = setOf(
    "and", "the", "for", "what", "how", "our", "with", "are", "can", "does",
    "is", "of", "to", "in", "on", "we", "do", "why", "should", "when", "where",
)

private val HAN_STOP = setOf(
    "什么", "如何", "应该", "我们", "哪些", "项目", "需要", "必须", "怎么", "可以", "是否",
    "为什么", "为何",
)

internal fun isHan(c: Char): Boolean = c in '\u3400'..'\u9fff'

/** Lexical terms: latin identifiers plus Chinese bigrams. Identifiers keep their original form too. */
internal fun terms(text: String, limit: Int = 4096): Set<String> {
    val words = linkedSetOf<String>()
    val latin = StringBuilder()
    var prevHan: Char? = null
    val chars = text.take(limit)
    fun flushLatin() {
        if (latin.isEmpty()) return
        val raw = latin.toString()
        latin.clear()
        if (raw.length <= 1 && raw.none { it.isDigit() }) return
        val lower = raw.lowercase()
        if (lower !in LATIN_STOP) words += lower
        stem(lower)?.let { words += it }
        splitIdentifier(raw).forEach { part ->
            val piece = part.lowercase()
            if (piece.length > 1 && piece !in LATIN_STOP) {
                words += piece
                stem(piece)?.let { words += it }
            }
        }
    }
    for (c in chars) {
        val han = isHan(c)
        if (!han && (c.isLetterOrDigit() || c == '_')) {
            latin.append(c)
        } else {
            flushLatin()
        }
        if (han && prevHan != null) {
            val gram = "$prevHan$c"
            if (gram !in HAN_STOP) words += gram
        }
        prevHan = if (han) c else null
    }
    flushLatin()
    return words
}

private fun stem(term: String): String? {
    if (term.length <= 3 || !term.endsWith('s') || term.endsWith("ss")) return null
    return term.dropLast(1)
}

internal fun splitIdentifier(raw: String): List<String> {
    val parts = mutableListOf<String>()
    val current = StringBuilder()
    fun flush() {
        if (current.isNotEmpty()) {
            parts += current.toString()
            current.clear()
        }
    }
    raw.forEachIndexed { index, c ->
        when {
            c == '_' -> flush()
            index > 0 && c.isUpperCase() && raw[index - 1].isLowerCase() -> {
                flush()
                current.append(c)
            }
            else -> current.append(c)
        }
    }
    flush()
    return parts
}

internal fun identifiers(text: String): Set<String> {
    val found = linkedSetOf<String>()
    val latin = StringBuilder()
    fun flush() {
        if (latin.length > 1) found += latin.toString()
        latin.clear()
    }
    for (c in text) {
        if (c.isLetterOrDigit() || c == '_') latin.append(c) else flush()
    }
    flush()
    return found
}

private val SECRET = Regex(
    "(api[_-]?key|secret|token|password|passwd)\\s*[:=]\\s*\\S+|sk-[A-Za-z0-9]{8,}|-----BEGIN ",
    RegexOption.IGNORE_CASE,
)

internal fun sensitive(text: String): Boolean = SECRET.containsMatchIn(text)

internal fun utf8Bytes(text: String): Int = text.encodeToByteArray().size

/** Conservative token meter: UTF-8 bytes. Never under-counts cl100k-style tokens for packed JSON. */
internal fun tokenCount(text: String): Int = utf8Bytes(text)
