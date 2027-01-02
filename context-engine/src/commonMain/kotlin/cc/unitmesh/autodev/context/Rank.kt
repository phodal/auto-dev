package cc.unitmesh.autodev.context

import kotlin.math.ln
import kotlin.math.sqrt

private const val K1 = 1.2
private const val B = 0.75

internal data class RankedSymbol(val symbol: SymbolSpan, val score: Double, val reason: String)

internal fun extraLiterals(queryTerms: Set<String>): List<String> =
    queryTerms.filter { it.contains("<<") || it.contains('*') || it.all(Char::isDigit) && it.length >= 3 }

private class Candidate {
    var file: String? = null
    var test: Boolean = false
    var score: Double = 0.0
    var link: Double = 0.0
    var lexical: Int? = null
    var passage: Int? = null
    var anchor: Int? = null
    var identifierScore: Double = 0.0
    var identifier: String? = null
    var fields: DoubleArray = DoubleArray(4)
}

internal fun rankSymbols(
    index: CodeIndex,
    query: String,
    extra: List<String> = emptyList(),
    functionsOnly: Boolean = false,
): List<RankedSymbol> {
    val queryTerms = (memoraQuery(query) + extra.flatMap { memoraQuery(it) } + extra.map { porter(it.lowercase()) }).distinct()
    if (queryTerms.isEmpty() && identifiers(query).isEmpty()) return emptyList()
    val source = if (functionsOnly) index.symbols.filter { it.kind == "function" } else index.symbols
    val docs = source.ifEmpty {
        index.files.map { file ->
            SymbolSpan(file.path.substringAfterLast('/'), file.path, 1, minOf(file.lines.size, 40), file.path)
        }
    }
    val scores = docs.associateWith { Candidate() }.toMutableMap()
    rankChannel(docs, queryTerms, 150) { symbol ->
        val file = index.byPath[symbol.path]
        Triple(
            stemmed(memoraTokens(symbol.name)),
            stemmed(memoraTokens(symbol.path)),
            stemmed(memoraTokens(rankingBody(index, symbol, file))),
        )
    }.forEachIndexed { rank, symbol -> scores.getValue(symbol).lexical = rank + 1 }

    val passages = docs.flatMap { symbol -> passageTexts(index, symbol).map { symbol to it } }
    rankPassages(passages, queryTerms).forEachIndexed { rank, symbol ->
        val candidate = scores.getValue(symbol)
        if (candidate.passage == null) candidate.passage = rank + 1
    }
    anchorPhrases(query)?.let { anchor ->
        rankAnchorPassages(passages, anchor.first, anchor.second).forEachIndexed { rank, symbol ->
            val candidate = scores.getValue(symbol)
            if (candidate.anchor == null) candidate.anchor = rank + 1
        }
    }
    fieldVotes(index, docs, queryTerms, scores)
    identifierVotes(index, docs, query, scores)

    val shortlist = mutableMapOf<SymbolSpan, DoubleArray>()
    for (symbol in docs) {
        val candidate = scores.getValue(symbol)
        val evidence = doubleArrayOf(
            candidate.lexical?.let { rr(it) * 0.8 } ?: 0.0,
            candidate.passage?.let { rr(it) * 0.20 } ?: 0.0,
            candidate.anchor?.let { rr(it) * 0.55 } ?: 0.0,
            0.0,
            0.0,
        )
        val lexical = evidence[0] + evidence[1]
        val fields = sqrt(candidate.fields.sumOf { it * it }) / 2.0
        candidate.score = candidate.identifierScore + evidence[2] + lexical + fields
        if (candidate.score >= 0.08) shortlist[symbol] = evidence
    }
    val fileBest = mutableMapOf<String, DoubleArray>()
    for ((symbol, evidence) in shortlist) {
        val candidate = scores.getValue(symbol)
        candidate.file = symbol.path
        candidate.test = symbol.isTest || index.byPath[symbol.path]?.kind == FileKind.TEST || testPath(symbol.path)
        val pool = fileBest.getOrPut(symbol.path) { DoubleArray(5) }
        for (i in evidence.indices) pool[i] = maxOf(pool[i], evidence[i])
    }
    for ((symbol, evidence) in shortlist) {
        val candidate = scores.getValue(symbol)
        candidate.score += 0.08 * (fileBest[symbol.path]?.sum() ?: 0.0)
        if (!preferredPath(symbol.path, candidate.test)) candidate.score *= roleWeight(evidence)
    }
    supportEnclosing(docs, scores)
    expandCalls(index, docs, scores)
    graphRank(index, docs, scores)

    val ranked = docs.mapNotNull { symbol ->
        val candidate = scores.getValue(symbol)
        val score = candidate.score + candidate.link
        if (score <= 0.0) null else RankedSymbol(symbol, score, if (candidate.identifier != null) "symbol" else "lexical")
    }.sortedWith(compareByDescending<RankedSymbol> { it.score }.thenBy { it.symbol.path }.thenBy { it.symbol.start })
    return reserveFiles(diversify(ranked, scores), scores, 12)
}

private fun bodyOf(index: CodeIndex, symbol: SymbolSpan, file: IndexedFile?): String {
    if (file == null) return symbol.signature
    return excerpt(file.lines, symbol.start, symbol.end)
}

private fun rankingBody(index: CodeIndex, symbol: SymbolSpan, file: IndexedFile?): String {
    if (file == null) return symbol.signature
    val docs = attachedComments(file.lines, symbol.start).takeLast(320)
    val body = excerpt(file.lines, symbol.start, symbol.end)
    return if (docs.isEmpty()) body else "$docs $body"
}

private fun attachedComments(lines: List<String>, start: Int): String {
    val comments = ArrayDeque<String>()
    var index = start - 2
    var block = false
    var retained = 0
    while (index >= 0) {
        val raw = lines[index]
        val trimmed = raw.trim()
        if (!block) {
            if (trimmed.isEmpty()) break
            val comment = trimmed.startsWith("//") ||
                trimmed.startsWith("*") ||
                trimmed.contains("/*") ||
                trimmed.contains("*/") ||
                trimmed.startsWith("#") && !trimmed.startsWith("#[")
            if (!comment) break
        }
        comments.addFirst(raw)
        retained += raw.length + 1
        if (trimmed.contains("*/") && !trimmed.contains("/*")) block = true
        if (block && trimmed.contains("/*")) block = false
        index--
        // Ranking keeps only the last 320 characters of the attached comment.
        if (retained >= 320) break
    }
    return comments.joinToString("\n")
}

private fun callBody(index: CodeIndex, docs: List<SymbolSpan>, symbol: SymbolSpan): String {
    val file = index.byPath[symbol.path] ?: return symbol.signature
    val nested = docs.filter { other ->
        other.path == symbol.path && other != symbol &&
            other.start >= symbol.start && other.end <= symbol.end &&
            (other.start > symbol.start || other.end < symbol.end)
    }
    if (nested.isEmpty()) return excerpt(file.lines, symbol.start, symbol.end)
    return (symbol.start..symbol.end).joinToString("\n") { line ->
        if (nested.any { line >= it.start && line <= it.end }) "" else file.lines.getOrElse(line - 1) { "" }
    }
}

private fun passageTexts(index: CodeIndex, symbol: SymbolSpan): List<String> {
    val file = index.byPath[symbol.path] ?: return listOf(symbol.signature)
    val lines = file.lines.subList((symbol.start - 1).coerceAtLeast(0), symbol.end.coerceAtMost(file.lines.size))
    val comments = attachedComments(file.lines, symbol.start).takeLast(320)
    val signature = file.lines.getOrNull(symbol.start - 1).orEmpty().trim().take(160)
    return packLines(lines).mapIndexed { indexOfChunk, body ->
        val prefix = if (indexOfChunk == 0) comments else signature
        if (prefix.isEmpty()) body else "$prefix $body"
    }
}

private fun packLines(lines: List<String>): List<String> {
    val pieces = mutableListOf<String>()
    for (line in lines) {
        var offset = 0
        while (line.length - offset > 1100) {
            pieces += line.substring(offset, offset + 1100)
            offset += 1100
        }
        pieces += line.substring(offset)
    }
    if (pieces.isEmpty()) return listOf("")
    val chunks = mutableListOf<String>()
    var start = 0
    while (start < pieces.size) {
        var end = start
        var used = 0
        while (end < pieces.size) {
            val length = pieces[end].length
            if (used + length > 1100) break
            used += length + 1
            end++
        }
        if (end == start) end = start + 1
        chunks += pieces.subList(start, end).joinToString("\n")
        start = end
    }
    return chunks
}

private fun stemmed(tokens: List<String>): List<String> = tokens.map { porter(it) }

private fun rankChannel(
    docs: List<SymbolSpan>,
    queryTerms: List<String>,
    limit: Int,
    columns: (SymbolSpan) -> Triple<List<String>, List<String>, List<String>>,
): List<SymbolSpan> {
    if (queryTerms.isEmpty()) return emptyList()
    val prepared = docs.map { columns(it) }
    val scores = fts5Scores(prepared, queryTerms)
    return docs.indices.filter { scores[it] > 0.0 }
        .sortedWith(compareByDescending<Int> { scores[it] }.thenBy { docs[it].path }.thenBy { docs[it].start })
        .take(limit)
        .map { docs[it] }
}

private fun rankPassages(passages: List<Pair<SymbolSpan, String>>, queryTerms: List<String>): List<SymbolSpan> {
    if (queryTerms.isEmpty() || passages.isEmpty()) return emptyList()
    val rows = passages.map { (symbol, text) ->
        Triple(stemmed(memoraTokens(symbol.name)), stemmed(memoraTokens(symbol.path)), stemmed(memoraTokens(text)))
    }
    val scores = fts5Scores(rows, queryTerms)
    val order = passages.indices.filter { scores[it] > 0.0 }
        .sortedWith(compareByDescending<Int> { scores[it] }.thenBy { passages[it].first.path }.thenBy { passages[it].first.start })
        .take(600)
    val seen = linkedSetOf<SymbolSpan>()
    for (i in order) seen += passages[i].first
    return seen.toList()
}

private fun fts5Scores(
    rows: List<Triple<List<String>, List<String>, List<String>>>,
    queryTerms: List<String>,
): DoubleArray {
    val scores = DoubleArray(rows.size)
    if (rows.isEmpty()) return scores
    val weights = doubleArrayOf(8.0, 3.0, 1.0)
    val lengths = rows.map { it.first.size + it.second.size + it.third.size }
    val avg = lengths.average().let { if (it <= 0.0) 1.0 else it }
    for (term in queryTerms.distinct()) {
        val hits = rows.count { term in it.first || term in it.second || term in it.third }
        if (hits == 0) continue
        var idf = ln((rows.size - hits + 0.5) / (hits + 0.5))
        if (idf <= 0.0) idf = 1e-6
        rows.forEachIndexed { i, cols ->
            val freq = weights[0] * cols.first.count { it == term } +
                weights[1] * cols.second.count { it == term } +
                weights[2] * cols.third.count { it == term }
            if (freq == 0.0) return@forEachIndexed
            val length = lengths[i].toDouble()
            scores[i] += idf * (freq * (K1 + 1.0)) / (freq + K1 * (1.0 - B + B * length / avg))
        }
    }
    return scores
}

private fun bm25Plain(docs: List<List<String>>, queryTerms: List<String>): DoubleArray {
    val rows = docs.map { Triple(emptyList<String>(), emptyList<String>(), it) }
    return fts5Scores(rows, queryTerms)
}

private fun anchorPhrases(task: String): Pair<List<List<String>>, Boolean>? {
    val mixed = task.any(::isHan)
    val words = mutableListOf<String>()
    val phrases = linkedSetOf<String>()
    val token = StringBuilder()
    fun flush() {
        if (token.isEmpty()) return
        val raw = token.toString().trim('.')
        token.clear()
        if (raw.isEmpty() || raw.first().isDigit()) return
        val normalized = memoraTokens(raw)
        if (normalized.size > 1) phrases += normalized.joinToString(" ")
        if (normalized.isNotEmpty()) words += normalized.joinToString(" ")
    }
    for (c in task) {
        if (c.code < 128 && (c.isLetterOrDigit() || c == '_' || c == '.')) token.append(c) else flush()
    }
    flush()
    val content = if (mixed) words.filter { phrase -> phrase.split(' ').none { it in FUNCTION_WORDS_FOR_ANCHOR } }.distinct().sorted() else words
    if (mixed && content.size > 1) {
        return listOf(content.flatMap { it.split(' ') }.map { porter(it) }) to true
    }
    if (!mixed) {
        for (i in 0 until content.size - 1) {
            val left = content[i]
            val right = content[i + 1]
            if (left.length > 1 && right.length > 1 && left !in FUNCTION_WORDS_FOR_ANCHOR && right !in FUNCTION_WORDS_FOR_ANCHOR) {
                phrases += "$left $right"
            }
        }
    }
    if (phrases.isEmpty()) return null
    return phrases.map { phrase -> phrase.split(' ').map { porter(it) } } to false
}

private fun rankAnchorPassages(passages: List<Pair<SymbolSpan, String>>, phrases: List<List<String>>, requireAll: Boolean): List<SymbolSpan> {
    val matched = passages.mapNotNull { (symbol, text) ->
        val tokens = stemmed(memoraTokens(text))
        val hit = if (requireAll) phrases.flatten().all { it in tokens } else phrases.any { phrase -> containsPhrase(tokens, phrase) }
        if (!hit) null else Triple(symbol, text, tokens)
    }
    if (matched.isEmpty()) return emptyList()
    val terms = phrases.flatten().distinct()
    val scores = fts5Scores(
        matched.map { (symbol, text, _) ->
            Triple(stemmed(memoraTokens(symbol.name)), stemmed(memoraTokens(symbol.path)), stemmed(memoraTokens(text)))
        },
        terms,
    )
    val order = matched.indices.filter { scores[it] > 0.0 }.sortedByDescending { scores[it] }
    val seen = linkedSetOf<SymbolSpan>()
    for (i in order) seen += matched[i].first
    return seen.toList()
}

private fun containsPhrase(tokens: List<String>, phrase: List<String>): Boolean {
    if (phrase.isEmpty() || tokens.size < phrase.size) return phrase.isNotEmpty() && phrase.all { it in tokens }
    if (phrase.size == 1) return phrase[0] in tokens
    for (start in 0..tokens.size - phrase.size) {
        if (phrase.indices.all { tokens[start + it] == phrase[it] }) return true
    }
    return false
}

private val FUNCTION_WORDS_FOR_ANCHOR = setOf(
    "a", "all", "an", "and", "are", "as", "at", "be", "but", "by", "can", "do", "for", "from",
    "how", "if", "in", "is", "of", "on", "or", "that", "the", "this", "to", "was", "what",
    "when", "where", "which", "who", "why", "will", "with", "would",
)

private fun fieldVotes(
    index: CodeIndex,
    docs: List<SymbolSpan>,
    queryTerms: List<String>,
    scores: Map<SymbolSpan, Candidate>,
) {
    val functions = docs.filter { it.kind == "function" }
    if (functions.isEmpty() || queryTerms.isEmpty()) return
    val columns = listOf<(SymbolSpan) -> String>(
        { it.signature },
        { rankingBody(index, it, index.byPath[it.path]) },
        { callNames(callBody(index, docs, it)).joinToString(" ") },
        { "" },
    )
    columns.forEachIndexed { field, text ->
        val tokenDocs = functions.map { stemmed(memoraTokens(text(it))) }
        val raw = bm25Plain(tokenDocs, queryTerms)
        val order = functions.indices.filter { raw[it] > 0.0 }.sortedByDescending { raw[it] }.take(64)
        val best = order.maxOfOrNull { raw[it] } ?: 0.0
        if (best <= 0.0) return@forEachIndexed
        order.forEachIndexed { rank, i ->
            scores.getValue(functions[i]).fields[field] = raw[i] / best * rr(rank + 1)
        }
    }
}

private fun identifierVotes(index: CodeIndex, docs: List<SymbolSpan>, query: String, scores: Map<SymbolSpan, Candidate>) {
    val mixed = query.any(::isHan)
    val tokens = identifiers(query).filter { word ->
        word.length >= 3 && (mixed || word.contains('_') || word.drop(1).any { it.isUpperCase() })
    }.map { it.lowercase() }.toSet()
    if (tokens.isEmpty()) return
    val kinds = setOf("function", "type", "enum", "interface", "macro")
    val counts = mutableMapOf<String, Int>()
    for (symbol in docs) {
        if (symbol.kind in kinds && symbol.bare.lowercase() in tokens) {
            val candidate = scores.getValue(symbol)
            candidate.identifier = symbol.bare.lowercase()
            candidate.identifierScore = 1.25
            counts[symbol.bare.lowercase()] = (counts[symbol.bare.lowercase()] ?: 0) + 1
        }
    }
    for (symbol in docs) {
        val stem = symbol.path.substringAfterLast('/').substringBeforeLast('.').lowercase()
        if (stem in tokens && symbol.kind in kinds) {
            val candidate = scores.getValue(symbol)
            if (candidate.identifierScore != 1.25) {
                candidate.identifier = stem
                candidate.identifierScore = 0.55
            }
        }
    }
    for (symbol in docs) {
        val candidate = scores.getValue(symbol)
        if (candidate.identifierScore == 1.25 && counts[candidate.identifier] == 1) candidate.identifierScore += 0.5
    }
}

private fun supportEnclosing(docs: List<SymbolSpan>, scores: Map<SymbolSpan, Candidate>) {
    val seeds = docs.filter { (scores[it]?.score ?: 0.0) > 0.0 }.sortedByDescending { scores.getValue(it).score }.take(12)
    val parents = mutableMapOf<SymbolSpan, Pair<Int, Double>>()
    for (seed in seeds) {
        val parent = docs.lastOrNull { other ->
            other.path == seed.path && other.kind == "function" && seed.name == other.name + "::" + seed.bare &&
                other.start <= seed.start && other.end >= seed.end && other != seed
        } ?: continue
        val current = parents[parent] ?: (0 to 0.0)
        parents[parent] = current.first + 1 to maxOf(current.second, scores.getValue(seed).score)
    }
    for ((parent, stat) in parents) {
        if (stat.first >= 2) {
            val candidate = scores.getValue(parent)
            candidate.score = maxOf(candidate.score, 0.85 * stat.second)
        }
    }
}

private data class CallEdge(val from: SymbolSpan, val to: SymbolSpan, val confidence: Double)

private data class CallSite(val name: String, val qualifier: String?, val receiver: String?, val method: Boolean)

private val SELF_RECEIVERS = setOf("self", "this", "Self")
private val LOCAL_QUALIFIERS = setOf("self", "crate", "super")

private fun ownerOf(symbol: SymbolSpan): String =
    symbol.name.substringBeforeLast("::", missingDelimiterValue = "")

private fun typedMethods(options: List<SymbolSpan>, owner: String, name: String): List<SymbolSpan> {
    if (owner.isEmpty()) return emptyList()
    return options.filter { candidate ->
        candidate.bare == name && (
            candidate.name == "$owner::$name" ||
                candidate.name.endsWith("::$owner::$name")
            )
    }
}

private fun callGraph(index: CodeIndex, docs: List<SymbolSpan>): List<CallEdge> {
    val functions = docs.filter { it.kind == "function" || it.kind == "macro" }
    val byBare = functions.groupBy { it.bare }
    val edges = mutableListOf<CallEdge>()
    for (symbol in docs) {
        val body = callBody(index, docs, symbol)
        val owner = ownerOf(symbol)
        for (site in callSites(body)) {
            if (site.name == symbol.bare) continue
            val options = byBare[site.name].orEmpty().filter { it != symbol }
            val target = resolveCall(symbol, owner, site, options) ?: continue
            edges += CallEdge(symbol, target.first, target.second)
        }
    }
    return edges.distinctBy { Triple(it.from, it.to, it.confidence) }
}

private fun resolveCall(
    symbol: SymbolSpan,
    owner: String,
    site: CallSite,
    options: List<SymbolSpan>,
): Pair<SymbolSpan, Double>? {
    if (site.method) {
        val receiver = site.receiver ?: return null
        val typed = when {
            receiver in SELF_RECEIVERS -> typedMethods(options, owner, site.name)
            receiver.first().isUpperCase() -> typedMethods(options, receiver, site.name)
            else -> emptyList()
        }
        return when {
            typed.size == 1 -> typed.first() to if (receiver in SELF_RECEIVERS) 0.9 else 0.75
            else -> typed.filter { it.path == symbol.path }.singleOrNull()?.let { it to 0.9 }
        }
    }
    val qualifier = when (site.qualifier) {
        "Self" -> owner.ifEmpty { null }
        else -> site.qualifier
    }
    val qualified = qualifier?.let { name ->
        options.filter { candidate ->
            candidate.name == "$name::${site.name}" ||
                candidate.name.endsWith("::$name::${site.name}") ||
                candidate.path.substringAfterLast('/').substringBeforeLast('.') == name
        }
    }.orEmpty()
    val local = options.filter { it.path == symbol.path }
    val moduleLocal = local.filter { ownerOf(it).isEmpty() }
    val localQualifier = site.qualifier == null || site.qualifier in LOCAL_QUALIFIERS
    return when {
        qualified.size == 1 -> qualified.first() to 1.0
        site.qualifier == "Self" -> typedMethods(options, owner, site.name).singleOrNull()?.let { it to 0.9 }
        site.qualifier in LOCAL_QUALIFIERS && moduleLocal.size == 1 -> moduleLocal.first() to 0.9
        localQualifier && local.size == 1 -> local.first() to if (ownerOf(local.first()) == symbol.name) 0.95 else 0.9
        localQualifier && options.size == 1 -> options.first() to 0.35
        else -> null
    }
}

private fun callNames(body: String): List<String> = callSites(body).map { it.name }

private fun callSites(body: String): List<CallSite> {
    val found = mutableListOf<CallSite>()
    val token = StringBuilder()
    var qualifier: String? = null
    var receiver: String? = null
    var method = false
    var index = 0
    while (index < body.length) {
        val c = body[index]
        if (c.isLetterOrDigit() || c == '_') {
            token.append(c)
        } else {
            if (token.length >= 2 && c == '(') {
                found += CallSite(token.toString(), qualifier, receiver, method)
            }
            if (c == ':' && body.getOrNull(index + 1) == ':' && token.isNotEmpty()) {
                qualifier = token.toString()
                receiver = null
                method = false
                token.clear()
                index += 2
                continue
            }
            if (c == '.' && token.isNotEmpty()) {
                receiver = token.toString()
                qualifier = null
                method = true
                token.clear()
                index++
                continue
            }
            method = false
            receiver = null
            if (c != ':') qualifier = null
            token.clear()
        }
        index++
    }
    return found
}

private fun expandCalls(index: CodeIndex, docs: List<SymbolSpan>, scores: Map<SymbolSpan, Candidate>) {
    val edges = callGraph(index, docs)
    val outgoing = edges.groupBy { it.from }
    val incoming = edges.groupBy { it.to }
    val seeds = docs.sortedWith(compareByDescending<SymbolSpan> { scores.getValue(it).score }.thenBy { it.path }.thenBy { it.start })
    var expanded = 0
    for (seed in seeds) {
        if (expanded == 24) break
        val seedScore = scores.getValue(seed).score
        if (seedScore <= 0.0) continue
        val links = (incoming[seed].orEmpty().map { it to true } + outgoing[seed].orEmpty().map { it to false })
            .map { (edge, inbound) ->
                val other = if (inbound) edge.from else edge.to
                val relevance = edge.confidence * (scores[other]?.score?.coerceAtLeast(0.0) ?: 0.0) + edge.confidence
                Triple(other, relevance, edge.confidence)
            }
            .distinctBy { it.first }
            .sortedByDescending { it.second }
        val scale = seedScore / (1.0 + seedScore + links.sumOf { it.second.coerceAtLeast(0.0) })
        for ((other, relevance, _) in links) {
            val bonus = scale * relevance
            val candidate = scores[other] ?: continue
            if (bonus > candidate.link) {
                candidate.link = bonus
                candidate.file = other.path
            }
        }
        expanded++
    }
}

private fun graphRank(index: CodeIndex, docs: List<SymbolSpan>, scores: Map<SymbolSpan, Candidate>) {
    val edges = callGraph(index, docs)
    val outgoing = edges.groupBy { it.from }
    val incoming = edges.groupBy { it.to }
    val seeds = docs.map { it to (scores.getValue(it).score + scores.getValue(it).link) }
        .filter { it.second > 0.0 }
        .sortedByDescending { it.second }
        .take(32)
    for ((seed, seedScore) in seeds) {
        val links = (incoming[seed].orEmpty().map { it.from to it.confidence } + outgoing[seed].orEmpty().map { it.to to it.confidence })
            .distinctBy { it.first }
            .map { (other, confidence) ->
                val relevance = confidence * ((scores[other]?.score ?: 0.0).coerceAtLeast(0.0) + 1.0)
                other to relevance
            }
            .sortedByDescending { it.second }
            .take(12)
        for ((other, relevance) in links) {
            val candidate = scores[other] ?: continue
            val bonus = seedScore * 0.35 * maxOf(relevance, 0.15)
            if (bonus > candidate.link) candidate.link = bonus
        }
    }
}

private fun diversify(ranked: List<RankedSymbol>, scores: Map<SymbolSpan, Candidate>): List<RankedSymbol> {
    val files = mutableMapOf<String, Int>()
    val names = mutableMapOf<String, Int>()
    val head = ranked.take(24).map { hit ->
        val fileCount = files[hit.symbol.path] ?: 0
        val nameCount = names[hit.symbol.bare] ?: 0
        files[hit.symbol.path] = fileCount + 1
        names[hit.symbol.bare] = nameCount + 1
        val penalty = 1.0 + 0.16 * minOf(maxOf(fileCount - 1, 0), 3) + 0.15 * nameCount
        hit.copy(score = hit.score / penalty)
    }.sortedWith(compareByDescending<RankedSymbol> { it.score }.thenBy { it.symbol.path }.thenBy { it.symbol.start })
    return head + ranked.drop(24)
}

private fun reserveFiles(ranked: List<RankedSymbol>, scores: Map<SymbolSpan, Candidate>, limit: Int): List<RankedSymbol> {
    val slots = minOf(maxOf((limit + 1) / 2, 3), 10, limit)
    if (slots < 2 || ranked.size < 3) return ranked
    val pool = ranked.take(limit * 4).toMutableList()
    val seen = mutableListOf<String>()
    var next = 0
    var i = 0
    while (i < pool.size) {
        val path = pool[i].symbol.path
        if (path in seen) {
            i++
            continue
        }
        seen += path
        val item = pool.removeAt(i)
        pool.add(next, item)
        next++
        if (next == slots) break
    }
    return pool + ranked.drop(limit * 4)
}

private fun rr(rank: Int): Double = 10.0 / (9.0 + rank)

private fun roleWeight(evidence: DoubleArray): Double {
    val positive = evidence.filter { it > 0.0 }
    if (positive.isEmpty()) return 0.5
    val sum = positive.sum()
    val squares = positive.sumOf { it * it }
    val support = if (squares > 0.0) sum * sum / squares else 1.0
    return support / (support + 1.0)
}

private fun testPath(path: String): Boolean =
    path.split('/', '.', '_', '-').any { it == "test" || it == "tests" || it == "spec" }

private fun preferredPath(path: String, isTest: Boolean): Boolean {
    val parts = path.split('/')
    val role = parts.dropLast(1).any { it in setOf("dist", "bundles", "generated", "__generated__", "docs", "examples", "demos", "tutorials") } ||
        path.endsWith(".min.js") || path.endsWith(".bundle.js") || path.endsWith(".d.ts") || path.endsWith(".pyi")
    if (role) return false
    if (isTest || testPath(path) || parts.any { it in setOf("__snapshots__", "fixtures", "testdata") }) return false
    return true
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

private fun lineScore(file: IndexedFile, query: String): Double {
    val queryTerms = terms(query)
    if (queryTerms.isEmpty()) return 0.0
    return queryTerms.count { it in file.terms }.toDouble()
}
