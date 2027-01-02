package cc.unitmesh.autodev.context

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val WIRE = Json { encodeDefaults = true; explicitNulls = false }

interface ContextSession {
    fun memoryStore(): MemoryStore
    fun index(): CodeIndexSnapshot
    fun search(query: String, limit: Int = 8): SearchResult
    fun recall(request: MemoryRecallRequest): MemoryRecallResult
    fun inspect(request: MemoryRecallRequest): MemoryRecallResult
    fun simulate(request: MemoryRecallRequest, trial: List<Long>): RecallInspection
    fun assemble(request: TaskContextRequest): TaskContext
    fun assembleText(request: TaskContextRequest): String = encodeTaskContext(assemble(request))
    fun recallText(request: MemoryRecallRequest): String = encodeRecall(recall(request))
}

class ContextEngine(
    private val workspace: ContextWorkspace,
    private val history: GitHistory = GitHistory { emptyList() },
    private val memory: MemoryStore = InMemoryMemoryStore(),
    private val workspaceName: String = "default",
) : ContextSession {
    private var cached: CodeIndex? = null

    override fun memoryStore(): MemoryStore = memory

    override fun index(): CodeIndexSnapshot {
        val index = ensureIndex()
        return CodeIndexSnapshot(index.files.size, index.symbols.size, workspace.head())
    }

    override fun search(query: String, limit: Int): SearchResult {
        validateQuery(query)
        if (limit !in 1..50) throw ContextEngineException("limit 须在 1..50")
        val index = ensureIndex()
        val extra = expandQuantities(query)
        val code = index.copy(
            files = index.files.filter { it.kind != FileKind.DOCUMENT },
            symbols = index.symbols.filter { index.byPath[it.path]?.kind != FileKind.DOCUMENT },
        )
        val hits = rankSymbols(code, query, extra)
            .take(limit)
            .map { it.toHit(index) }
        return SearchResult(query, hits)
    }

    override fun recall(request: MemoryRecallRequest): MemoryRecallResult = recallMemories(memory, request)

    override fun inspect(request: MemoryRecallRequest): MemoryRecallResult = recall(request)

    override fun simulate(request: MemoryRecallRequest, trial: List<Long>): RecallInspection {
        val actual = recallMemories(memory, request)
        val preview = recallMemories(memory, request, trial.toSet())
        return RecallInspection(actual, preview)
    }

    override fun assemble(request: TaskContextRequest): TaskContext {
        validateQuery(request.query)
        val limits = BudgetLimits.resolve(request.budgetBytes, request.budgetTokens)
        val intent = resolveIntent(request.intent, request.query)
        val index = ensureIndex()
        val hits = rankedHits(request.query, request.files, request.symbols)
        val codeEvidence = hits.map { hit ->
            val file = index.byPath.getValue(hit.symbol.path)
            TaskEvidence(
                source = when (file.kind) {
                    FileKind.TEST -> "test"
                    FileKind.DOCUMENT -> "document"
                    FileKind.CODE -> "code"
                },
                path = hit.symbol.path,
                start = hit.symbol.start,
                end = hit.symbol.end,
                excerpt = excerpt(file.lines, hit.symbol.start, hit.symbol.end),
                symbol = hit.symbol.name,
                reason = hit.reason,
            )
        }
        val memories = if (intent.rules || request.intent == "auto") {
            recallMemories(
                memory,
                MemoryRecallRequest(request.query, budget = limits.bytes, files = request.files, symbols = request.symbols),
            ).selected.let { ids ->
                val active = memory.list().filter { it.state == MemoryState.ACTIVE }.associateBy { it.id }
                ids.mapNotNull { active[it] }
            }
                .map { record ->
                    TaskEvidence(
                        source = "approved_memory",
                        id = record.id,
                        kind = record.kind.name.lowercase(),
                        content = record.content,
                    )
                }
        } else emptyList()
        val commits = history.commits(32).map { commit ->
            TaskEvidence(
                source = "commit",
                sha = commit.sha,
                parent = commit.parent,
                time = commit.time,
                subject = commit.subject,
                body = commit.body.take(400),
                files = commit.files.take(8),
                reason = "history",
            )
        }.filter { evidence ->
            val blob = listOfNotNull(evidence.subject, evidence.body).joinToString(" ") + evidence.files.joinToString(" ")
            terms(request.query).any { it in terms(blob) } ||
                identifiers(request.query).any { id -> blob.contains(id) } ||
                intent.history
        }

        val ordered = when (intent.mode()) {
            "why" -> commits.take(2) + codeEvidence + memories + commits.drop(2)
            "should" -> memories.take(2) + codeEvidence + commits + memories.drop(2)
            else -> codeEvidence + memories + if (intent.history) commits else emptyList()
        }

        return pack(intent.mode(), limits, ordered, codeEvidence.sumOf { (it.end ?: 0) - (it.start ?: 0) + 1 }, workspace.head())
    }

    private fun pack(intent: String, limits: BudgetLimits, candidates: List<TaskEvidence>, candidateLines: Int, head: String?): TaskContext {
        val selected = mutableListOf<TaskEvidence>()
        var omitted = 0
        var omittedLines = 0
        fun snapshot(evidence: List<TaskEvidence>, omittedCount: Int, omittedLineCount: Int, usedBytes: Int, usedTokens: Int?) =
            TaskContext(
                workspace = workspaceName,
                head = head,
                intent = intent,
                limitBytes = limits.bytes,
                usedBytes = usedBytes,
                limitTokens = limits.tokens,
                usedTokens = usedTokens,
                omittedLines = omittedLineCount,
                omitted = omittedCount,
                coverage = if (evidence.isEmpty()) "none" else "evidence",
                evidence = evidence,
            )

        fun measure(evidence: List<TaskEvidence>, omittedCount: Int, omittedLineCount: Int): Pair<TaskContext, String>? {
            var used = 0
            var tokens: Int? = if (limits.tokens != null) 0 else null
            repeat(8) {
                val ctx = snapshot(evidence, omittedCount, omittedLineCount, used, tokens)
                val wire = WIRE.encodeToString(ctx)
                val bytes = utf8Bytes(wire)
                val nextTokens = limits.tokens?.let { tokenCount(wire) }
                if (bytes == used && nextTokens == tokens) {
                    return if (limits.fits(wire)) ctx to wire else null
                }
                used = bytes
                tokens = nextTokens
            }
            val ctx = snapshot(evidence, omittedCount, omittedLineCount, used, tokens)
            val wire = WIRE.encodeToString(ctx)
            return if (limits.fits(wire)) ctx to wire else null
        }

        val empty = measure(emptyList(), candidates.size, candidateLines)
            ?: throw ContextEngineException("BUDGET_TOO_SMALL")

        var best = empty.first
        for (item in candidates) {
            val trial = selected + item
            val packed = measure(trial, candidates.size - trial.size, omittedLines)
            if (packed != null) {
                selected += item
                best = packed.first
            } else {
                omitted++
                if (item.start != null && item.end != null) omittedLines += item.end - item.start + 1
            }
        }
        measure(selected, omitted, omittedLines)?.first?.let { return it }
        val kept = selected.toMutableList()
        while (kept.isNotEmpty()) {
            kept.removeAt(kept.lastIndex)
            measure(kept, candidates.size - kept.size, omittedLines)?.first?.let { return it }
        }
        return empty.first
    }

    private fun rankedHits(
        query: String,
        files: List<String> = emptyList(),
        symbols: List<String> = emptyList(),
    ): List<RankedSymbol> {
        val index = ensureIndex()
        val extra = expandQuantities(query)
        var ranked = rankSymbols(index, query, extra)
        if (files.isNotEmpty()) {
            ranked = ranked.sortedByDescending { hit -> if (hit.symbol.path in files) hit.score + 5 else hit.score }
        }
        if (symbols.isNotEmpty()) {
            ranked = ranked.sortedByDescending { hit ->
                if (symbols.any { it.equals(hit.symbol.bare, true) || it.equals(hit.symbol.name, true) }) hit.score + 6 else hit.score
            }
        }
        val fused = fuseFiles(ranked, index, query, 8)
        val byFile = ranked.groupBy { it.symbol.path }
        val ordered = fused.flatMap { path -> byFile[path].orEmpty() } + ranked.filter { it.symbol.path !in fused }
        val names = identifiers(query)
        val definitions = ordered.filter { hit -> names.any { it.equals(hit.symbol.bare, ignoreCase = true) } }
        val calls = followCalls(index, definitions.ifEmpty { ordered }, 16)
        return (definitions + ordered + calls).distinctBy { Triple(it.symbol.path, it.symbol.start, it.symbol.end) }
    }

    private fun ensureIndex(): CodeIndex = cached ?: buildIndex(workspace).also { cached = it }

    private fun validateQuery(query: String) {
        if (query.trim().isEmpty() || query.length > 4096 || sensitive(query)) {
            throw ContextEngineException("查询无效或包含敏感字段")
        }
    }
}

data class CodeIndexSnapshot(val files: Int, val symbols: Int, val head: String?)

private fun RankedSymbol.toHit(index: CodeIndex): SearchHit {
    val file = index.byPath.getValue(symbol.path)
    return SearchHit(
        path = symbol.path,
        start = symbol.start,
        end = symbol.end,
        excerpt = excerpt(file.lines, symbol.start, symbol.end),
        symbol = symbol.name,
        kind = when (file.kind) {
            FileKind.TEST -> EvidenceKind.TEST
            FileKind.DOCUMENT -> EvidenceKind.DOCUMENT
            FileKind.CODE -> EvidenceKind.CODE
        },
        score = score,
        reason = reason,
    )
}

fun encodeTaskContext(context: TaskContext): String = WIRE.encodeToString(context)

fun encodeRecall(result: MemoryRecallResult): String = WIRE.encodeToString(result)
