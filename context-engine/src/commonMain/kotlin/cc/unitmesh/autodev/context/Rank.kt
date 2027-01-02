package cc.unitmesh.autodev.context

import kotlin.math.ln

private const val K1 = 1.2
private const val B = 0.75

internal data class RankedSymbol(val symbol: SymbolSpan, val score: Double, val reason: String)

internal fun extraLiterals(queryTerms: Set<String>): List<String> =
    queryTerms.filter { it.contains("<<") || it.contains('*') || it.all(Char::isDigit) && it.length >= 3 }

internal fun rankSymbols(index: CodeIndex, query: String, extra: List<String> = emptyList()): List<RankedSymbol> {
    val queryTerms = (terms(query) + extra.flatMap { terms(it) } + extra.map { it.lowercase() } + extra).toSet()
    if (queryTerms.isEmpty() && identifiers(query).isEmpty()) return emptyList()
    val docs = index.symbols.ifEmpty {
        index.files.map { file ->
            SymbolSpan(file.path.substringAfterLast('/'), file.path, 1, minOf(file.lines.size, 40), file.path)
        }
    }
    val avgLen = docs.map { symbolLength(index, it) }.average().coerceAtLeast(1.0)
    val df = mutableMapOf<String, Int>()
    val tfs = docs.map { symbol ->
        val tf = symbolTf(index, symbol)
        tf.keys.forEach { df[it] = (df[it] ?: 0) + 1 }
        tf
    }
    val n = docs.size.coerceAtLeast(1)
    val queryIds = identifiers(query)
    val lowerFiles = index.files.associate { it.path to it.text.lowercase() }
    return docs.mapIndexed { i, symbol ->
        var score = 0.0
        val tf = tfs[i]
        val len = symbolLength(index, symbol).toDouble()
        for (term in queryTerms) {
            val freq = tf[term] ?: 0
            if (freq == 0) continue
            val idf = ln(1.0 + (n - (df[term] ?: 0) + 0.5) / ((df[term] ?: 0) + 0.5))
            score += idf * (freq * (K1 + 1)) / (freq + K1 * (1 - B + B * len / avgLen))
        }
        var reason = "lexical"
        if (queryIds.any { it.equals(symbol.name, ignoreCase = true) }) {
            score += 8.0
            reason = "symbol"
        }
        val haystack = (lowerFiles[symbol.path].orEmpty() + " " + symbol.signature).lowercase()
        if (queryTerms.any { term -> term.length >= 2 && haystack.contains(term) } && score == 0.0) {
            score += 0.5
        }
        extraLiterals(queryTerms).forEach { literal ->
            if (haystack.contains(literal.lowercase())) {
                score += 6.0
                reason = "quantity"
            }
        }
        val file = index.byPath[symbol.path]
        if (file?.kind == FileKind.TEST && queryTerms.any { it.contains("test") || it == "测试" }) {
            score += 1.5
        }
        RankedSymbol(symbol, score, reason)
    }.filter { it.score > 0.0 }
        .sortedWith(compareByDescending<RankedSymbol> { it.score }.thenBy { it.symbol.path }.thenBy { it.symbol.start })
}

internal fun fuseFiles(ranked: List<RankedSymbol>, index: CodeIndex, query: String, limit: Int): List<String> {
    val symbolOrder = ranked.map { it.symbol.path }.distinct()
    val lineOrder = index.files.map { file ->
        file.path to lineScore(file, query)
    }.filter { it.second > 0.0 }
        .sortedByDescending { it.second }
        .map { it.first }
    val votes = mutableMapOf<String, Double>()
    fun vote(order: List<String>) {
        order.take(limit.coerceAtLeast(1)).forEachIndexed { i, path ->
            votes[path] = (votes[path] ?: 0.0) + 1.0 / (limit + i + 1.0)
        }
    }
    vote(symbolOrder)
    vote(lineOrder)
    return votes.entries.sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key })
        .map { it.key }
}

internal fun followCalls(index: CodeIndex, seeds: List<RankedSymbol>, limit: Int): List<RankedSymbol> {
    val names = seeds.take(8).map { it.symbol.name }.toSet()
    if (names.isEmpty()) return emptyList()
    val extra = mutableListOf<RankedSymbol>()
    for (file in index.files) {
        file.lines.forEachIndexed { i, line ->
            val hit = names.firstOrNull { name -> containsIdentifier(line, name) } ?: return@forEachIndexed
            val owner = file.symbols.lastOrNull { it.start <= i + 1 } 
            if (owner != null && owner.name == hit && owner.start == i + 1) return@forEachIndexed
            extra += RankedSymbol(
                SymbolSpan(owner?.name ?: hit, file.path, (i + 1 - 1).coerceAtLeast(1), minOf(file.lines.size, i + 3), line.trim()),
                score = 1.0,
                reason = if (file.kind == FileKind.TEST) "test" else "call",
            )
        }
    }
    return extra.distinctBy { it.symbol.path to it.symbol.start }.take(limit)
}

internal fun containsIdentifier(line: String, name: String): Boolean {
    var from = 0
    while (true) {
        val at = line.indexOf(name, from)
        if (at < 0) return false
        val left = at == 0 || !line[at - 1].isLetterOrDigit() && line[at - 1] != '_'
        val right = at + name.length == line.length || !line[at + name.length].isLetterOrDigit() && line[at + name.length] != '_'
        if (left && right) return true
        from = at + 1
    }
}

private fun symbolLength(index: CodeIndex, symbol: SymbolSpan): Int {
    val file = index.byPath[symbol.path] ?: return 1
    return excerpt(file.lines, symbol.start, symbol.end).length.coerceAtLeast(1)
}

private fun symbolTf(index: CodeIndex, symbol: SymbolSpan): Map<String, Int> {
    val file = index.byPath[symbol.path] ?: return emptyMap()
    return recountLocal(symbol.name + " " + symbol.signature + " " + excerpt(file.lines, symbol.start, symbol.end) + " " + symbol.path)
}

private fun recountLocal(text: String): Map<String, Int> {
    val counts = mutableMapOf<String, Int>()
    for (term in terms(text, 20_000)) counts[term] = 1
    // Give repeated identifier hits a second chance through raw scan.
    identifiers(text).forEach { id ->
        val key = id.lowercase()
        counts[key] = (counts[key] ?: 0) + 1
    }
    return counts
}

private fun lineScore(file: IndexedFile, query: String): Double {
    val queryTerms = terms(query)
    if (queryTerms.isEmpty()) return 0.0
    return queryTerms.count { it in file.terms }.toDouble()
}
