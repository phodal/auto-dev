package cc.unitmesh.autodev.context

internal enum class FileKind { CODE, TEST, DOCUMENT }

internal data class SymbolSpan(
    val name: String,
    val path: String,
    val start: Int,
    val end: Int,
    val signature: String,
)

internal data class IndexedFile(
    val path: String,
    val text: String,
    val lines: List<String>,
    val kind: FileKind,
    val terms: Map<String, Int>,
    val symbols: List<SymbolSpan>,
)

internal data class CodeIndex(val files: List<IndexedFile>, val symbols: List<SymbolSpan>) {
    val byPath: Map<String, IndexedFile> = files.associateBy { it.path }
}

private val IGNORE_DIR = setOf(
    ".git", ".gradle", ".idea", ".autodev", "build", "node_modules", "dist", "out", "target", ".kotlin",
)

private val TEXT_EXT = setOf(
    "kt", "kts", "java", "rs", "py", "js", "mjs", "cjs", "ts", "tsx", "jsx", "go", "c", "h", "cc", "cpp",
    "hpp", "cs", "rb", "php", "swift", "scala", "md", "txt", "rst", "json", "toml", "yml", "yaml", "xml",
    "gradle", "properties", "sql", "sh",
)

private val SYMBOL = Regex(
    """(?:^|\s)(?:(?:public|private|protected|internal|pub|export|async|suspend|override|open|static|final)\s+){0,8}(?:(?:fun|function|def|fn|func)\s+([A-Za-z_][A-Za-z0-9_]*)|(?:class|interface|object|struct|enum|trait|record)\s+([A-Za-z_][A-Za-z0-9_]*))""",
)

internal fun visiblePath(path: String): Boolean {
    val parts = path.replace('\\', '/').split('/')
    if (parts.any { it in IGNORE_DIR || it.startsWith('.') && it != "." }) return false
    val name = parts.last()
    val ext = name.substringAfterLast('.', missingDelimiterValue = "").lowercase()
    return ext.isEmpty() || ext in TEXT_EXT
}

internal fun classify(path: String): FileKind {
    val lower = path.replace('\\', '/').lowercase()
    val name = lower.substringAfterLast('/')
    if (lower.endsWith(".md") || lower.endsWith(".txt") || lower.endsWith(".rst")) return FileKind.DOCUMENT
    val parts = lower.split('/')
    if (parts.any { it == "test" || it == "tests" || it == "spec" || it == "specs" }) return FileKind.TEST
    if (name.startsWith("test") || name.endsWith("test.kt") || name.endsWith("test.java") ||
        name.endsWith("_test.rs") || name.endsWith("_test.py") || name.endsWith("_test.go") ||
        name.endsWith(".test.js") || name.endsWith(".test.ts") || name.endsWith(".spec.js") || name.endsWith(".spec.ts")
    ) return FileKind.TEST
    return FileKind.CODE
}

internal fun buildIndex(workspace: ContextWorkspace): CodeIndex {
    val files = mutableListOf<IndexedFile>()
    val symbols = mutableListOf<SymbolSpan>()
    for (source in workspace.files()) {
        val path = source.path.replace('\\', '/')
        if (!visiblePath(path)) continue
        if (source.text.length > 1_000_000) continue
        if (source.text.any { it == '\u0000' }) continue
        val lines = source.text.split('\n')
        val extracted = extractSymbols(path, lines)
        val found = extracted.ifEmpty { fallbackSpans(path, lines) }
        val indexed = IndexedFile(
            path = path,
            text = source.text,
            lines = lines,
            kind = classify(path),
            terms = termFrequency(source.text + " " + path),
            symbols = found,
        )
        files += indexed
        symbols += found
    }
    return CodeIndex(files.sortedBy { it.path }, symbols)
}

internal fun extractSymbols(path: String, lines: List<String>): List<SymbolSpan> {
    val starts = mutableListOf<Pair<Int, String>>()
    lines.forEachIndexed { index, line ->
        if (line.length > 2_000) return@forEachIndexed
        val match = SYMBOL.find(line) ?: return@forEachIndexed
        val name = match.groupValues[1].ifEmpty { match.groupValues[2] }
        if (name.isNotEmpty()) starts += (index + 1) to name
    }
    return starts.mapIndexed { i, (start, name) ->
        val next = starts.getOrNull(i + 1)?.first ?: (lines.size + 1)
        val end = minOf(lines.size, maxOf(start, next - 1), start + 80)
        SymbolSpan(name, path, start, end, lines[start - 1].trim())
    }
}

internal fun fallbackSpans(path: String, lines: List<String>): List<SymbolSpan> {
    val total = lines.size.coerceAtLeast(1)
    val spans = mutableListOf<SymbolSpan>()
    var start = 1
    val name = path.substringAfterLast('/')
    while (start <= total) {
        val end = minOf(total, start + 39)
        spans += SymbolSpan(name, path, start, end, lines.getOrNull(start - 1).orEmpty().trim())
        start = end + 1
    }
    return spans
}

internal fun termFrequency(text: String): Map<String, Int> = recount(text)

private fun recount(text: String): Map<String, Int> {
    val counts = mutableMapOf<String, Int>()
    val latin = StringBuilder()
    var prevHan: Char? = null
    fun flush() {
        if (latin.length > 1 || latin.any { it.isDigit() }) {
            val raw = latin.toString()
            val lower = raw.lowercase()
            counts[lower] = (counts[lower] ?: 0) + 1
            splitIdentifier(raw).forEach { part ->
                val piece = part.lowercase()
                if (piece.length > 1) counts[piece] = (counts[piece] ?: 0) + 1
            }
        }
        latin.clear()
    }
    for (c in text.take(200_000)) {
        val han = isHan(c)
        if (!han && (c.isLetterOrDigit() || c == '_')) latin.append(c) else flush()
        if (han && prevHan != null) {
            val gram = "$prevHan$c"
            counts[gram] = (counts[gram] ?: 0) + 1
        }
        prevHan = if (han) c else null
    }
    flush()
    return counts
}

internal fun excerpt(lines: List<String>, start: Int, end: Int): String {
    val from = start.coerceAtLeast(1)
    val to = end.coerceAtMost(lines.size)
    if (from > to) return ""
    return lines.subList(from - 1, to).joinToString("\n")
}

internal fun expandQuantities(query: String): List<String> {
    val extra = mutableListOf<String>()
    val kib = Regex("""(\d+)\s*(KiB|KB|kb|kib)""", RegexOption.IGNORE_CASE)
    for (match in kib.findAll(query)) {
        val n = match.groupValues[1].toIntOrNull() ?: continue
        extra += "${n}<<10"
        extra += (n * 1024).toString()
        extra += "$n * 1024"
    }
    return extra
}
