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

private val FUNCTION_WORDS = setOf(
    "a", "all", "an", "and", "are", "as", "at", "be", "but", "by", "can", "do", "for", "from",
    "how", "if", "in", "is", "of", "on", "or", "that", "the", "this", "to", "was", "what",
    "whatever", "when", "whenever", "where", "wherein", "wherever", "which", "who", "whoever",
    "whom", "whomever", "whoooooo", "whose", "wht", "why", "will", "with", "would",
    "上", "下", "与", "中", "为", "之", "也", "也是", "了", "于", "亦", "什么", "从", "以", "以及",
    "会", "但", "何方", "其他", "则", "到", "前", "又", "及", "可", "可以", "后", "向", "和", "哪",
    "哪里", "因", "因为", "在", "大", "对", "将", "小", "就", "并", "总", "或", "所", "新", "时",
    "是", "来", "甚么", "由于", "的", "着", "而", "能", "自", "至", "被", "要", "该", "谁", "还",
    "这", "这些", "都",
)

/** Memora index tokens: camel-case splits, the first Han character of a run, then overlapping bigrams. */
internal fun memoraTokens(text: String): List<String> {
    val out = mutableListOf<String>()
    val latin = StringBuilder()
    var prev: Char? = null
    fun flush() {
        if (latin.isNotEmpty()) {
            out += latin.toString()
            latin.clear()
        }
    }
    for (c in text) {
        if (isHan(c)) {
            flush()
            val previous = prev
            // Memora emits the first Han character, then overlapping bigrams only.
            if (previous != null && isHan(previous)) out += "$previous$c" else out += c.toString()
        } else if (c.isLetterOrDigit()) {
            if (c.isUpperCase() && prev?.isLowerCase() == true) flush()
            latin.append(c.lowercaseChar())
        } else {
            flush()
        }
        prev = c
    }
    flush()
    return out
}

internal fun memoraQuery(task: String): List<String> {
    val protected = mutableSetOf<String>()
    val token = StringBuilder()
    fun consider() {
        if (token.isEmpty()) return
        val raw = token.toString().trimEnd('.', ':')
        token.clear()
        val compound = raw.contains('_') || raw.contains("::") || raw.contains('.') || raw.contains('(') || raw.contains('`') ||
            (raw.firstOrNull()?.isUpperCase() == true && raw.drop(1).any { it.isUpperCase() })
        if (compound) {
            memoraTokens(raw).filter { it in FUNCTION_WORDS }.forEach { protected += it }
        }
    }
    for (c in task) {
        if (c.isLetterOrDigit() || c in "_.:(`") token.append(c) else consider()
    }
    consider()
    val words = linkedSetOf<String>()
    for (term in memoraTokens(task)) {
        // Rust str::len is UTF-8 bytes, so a single Han character stays in the query.
        if (utf8Bytes(term) > 1 && (term !in FUNCTION_WORDS || term in protected)) words += porter(term)
    }
    if (words.isEmpty()) {
        memoraTokens(task).filter { utf8Bytes(it) > 1 }.forEach { words += porter(it) }
    }
    return words.toList()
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
