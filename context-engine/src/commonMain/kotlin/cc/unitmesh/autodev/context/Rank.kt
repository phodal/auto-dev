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
    val definitions = bm25(docs, queryTerms) { symbol -> symbol.name + " " + symbol.signature + " " + symbol.path }
    val passages = bm25(docs, queryTerms) { symbol ->
        val file = index.byPath[symbol.path]
        if (file == null) symbol.signature else excerpt(file.lines, symbol.start, symbol.end)
    }
    val defRank = ranks(definitions)
    val passRank = ranks(passages)
    val queryIds = identifiers(query)
    val fileBest = mutableMapOf<String, Double>()
    val scored = docs.mapIndexed { i, symbol ->
        val lexical = 0.8 * rankVote(defRank[i]) + 0.2 * rankVote(passRank[i])
        var score = lexical
        var reason = "lexical"
        val named = queryIds.any { id ->
            (id.contains('_') || id.contains("::") || id.any(Char::isUpperCase)) &&
                (id.equals(symbol.bare, ignoreCase = true) || id.equals(symbol.name, ignoreCase = true))
        }
        if (named) {
            score += 10.0
            reason = "symbol"
        }
        val file = index.byPath[symbol.path]
        val haystack = ((file?.text ?: "") + " " + symbol.signature).lowercase()
        extraLiterals(queryTerms).forEach { literal ->
            if (haystack.contains(literal.lowercase())) {
                score += 6.0
                reason = "quantity"
            }
        }
        if (file?.kind == FileKind.TEST && queryTerms.any { it.contains("test") || it == "测试" }) score += 1.5
        if (score > 0.0) fileBest[symbol.path] = maxOf(fileBest[symbol.path] ?: 0.0, lexical)
        RankedSymbol(symbol, score, reason)
    }
    return scored.map { hit ->
        val support = 0.08 * (fileBest[hit.symbol.path] ?: 0.0)
        hit.copy(score = hit.score + if (hit.score > 0.0) support else 0.0)
    }.filter { it.score > 0.0 }
        .sortedWith(compareByDescending<RankedSymbol> { it.score }.thenBy { it.symbol.path }.thenBy { it.symbol.start })
}

private fun rankVote(rank: Int?): Double = if (rank == null) 0.0 else 10.0 / (9.0 + rank)

private fun ranks(scores: List<Double>): Map<Int, Int> {
    val order = scores.indices.filter { scores[it] > 0.0 }.sortedByDescending { scores[it] }
    return order.mapIndexed { index, doc -> doc to index + 1 }.toMap()
}

private fun bm25(docs: List<SymbolSpan>, queryTerms: Set<String>, text: (SymbolSpan) -> String): List<Double> {
    val tfs = docs.map { symbol ->
        val counts = mutableMapOf<String, Int>()
        for (term in terms(text(symbol), 20_000)) counts[term] = (counts[term] ?: 0) + 1
        counts
    }
    val df = mutableMapOf<String, Int>()
    tfs.forEach { tf -> tf.keys.forEach { df[it] = (df[it] ?: 0) + 1 } }
    val lengths = tfs.map { tf -> tf.values.sum().coerceAtLeast(1) }
    val avg = lengths.average().coerceAtLeast(1.0)
    val n = docs.size.coerceAtLeast(1)
    return docs.indices.map { i ->
        var score = 0.0
        val len = lengths[i].toDouble()
        for (term in queryTerms) {
            val freq = tfs[i][term] ?: 0
            if (freq == 0) continue
            val idf = ln(1.0 + (n - (df[term] ?: 0) + 0.5) / ((df[term] ?: 0) + 0.5))
            score += idf * (freq * (K1 + 1)) / (freq + K1 * (1 - B + B * len / avg))
        }
        score
    }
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
    val names = seeds.take(8).map { it.symbol.bare }.toSet()
    if (names.isEmpty()) return emptyList()
    val extra = mutableListOf<RankedSymbol>()
    for (file in index.files) {
        file.lines.forEachIndexed { i, line ->
            val hit = names.firstOrNull { name -> containsIdentifier(line, name) } ?: return@forEachIndexed
            val owner = file.symbols.lastOrNull { it.start <= i + 1 } 
            if (owner != null && owner.bare == hit && owner.start == i + 1) return@forEachIndexed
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
