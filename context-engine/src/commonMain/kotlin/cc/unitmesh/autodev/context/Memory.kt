package cc.unitmesh.autodev.context

class InMemoryMemoryStore : MemoryStore {
    private val records = mutableListOf<MemoryRecord>()
    private var nextId = 1L

    override fun list(): List<MemoryRecord> = records.toList()

    override fun store(
        content: String,
        kind: MemoryKind,
        files: List<String>,
        symbols: List<String>,
    ): MemoryRecord {
        val text = content.trim()
        if (text.isEmpty() || text.length > 8192) throw ContextEngineException("记忆内容无效")
        if (sensitive(text)) throw ContextEngineException("记忆内容包含敏感字段")
        val record = MemoryRecord(nextId++, kind, text, MemoryState.PENDING, files, symbols)
        records += record
        return record
    }

    override fun review(id: Long, approve: Boolean): MemoryRecord {
        val index = records.indexOfFirst { it.id == id }
        if (index < 0) throw ContextEngineException("未找到记忆 $id")
        val current = records[index]
        if (current.state == MemoryState.REVOKED) throw ContextEngineException("记忆 $id 已撤销")
        val updated = current.copy(state = if (approve) MemoryState.ACTIVE else MemoryState.REVOKED)
        records[index] = updated
        return updated
    }

    fun replaceAll(items: List<MemoryRecord>) {
        records.clear()
        records += items
        nextId = (items.maxOfOrNull { it.id } ?: 0L) + 1
    }
}

internal fun memoryLine(record: MemoryRecord): String = "[#${record.id}] ${record.content}\n"

internal fun recallMemories(
    store: MemoryStore,
    request: MemoryRecallRequest,
    trial: Set<Long> = emptySet(),
): MemoryRecallResult {
    if (request.task.length > 4096 || sensitive(request.task)) {
        throw ContextEngineException("查询无效或包含敏感字段")
    }
    if (request.files.size + request.symbols.size > 64 ||
        (request.files + request.symbols).any { it.isBlank() || it.length > 1024 }
    ) {
        throw ContextEngineException("任务提示无效")
    }
    val queryTerms = terms(request.task)
    val ranked = store.list()
        .filter { it.state == MemoryState.ACTIVE || it.id in trial }
        .map { record -> record to memoryScore(record, queryTerms, request) }
        .filter { it.second > 0.0 || request.files.isNotEmpty() || request.symbols.isNotEmpty() }
        .filter { (record, score) ->
            score > 0.0 || anchored(record, request)
        }
        .sortedWith(compareByDescending<Pair<MemoryRecord, Double>> { it.second }.thenBy { it.first.id })
        .map { it.first }
        .filter { record ->
            if (request.files.isEmpty() && request.symbols.isEmpty()) true
            else anchored(record, request) || terms(record.content).any { it in queryTerms }
        }
        .let { hits ->
            if (request.files.isEmpty() && request.symbols.isEmpty()) hits
            else hits.filter { anchored(it, request) }
        }

    val selected = mutableListOf<Long>()
    val overBudget = mutableListOf<Long>()
    val text = StringBuilder()
    val limit = request.limit ?: Int.MAX_VALUE
    for (record in ranked) {
        val line = memoryLine(record)
        if (selected.size >= limit) break
        if (utf8Bytes(text.toString() + line) > request.budget) {
            overBudget += record.id
            continue
        }
        text.append(line)
        selected += record.id
    }
    return MemoryRecallResult(text.toString(), selected, overBudget, utf8Bytes(text.toString()))
}

private fun anchored(record: MemoryRecord, request: MemoryRecallRequest): Boolean {
    val fileHit = request.files.any { hint ->
        record.files.any { it == hint } || record.content.contains(hint)
    }
    val symbolHit = request.symbols.any { hint ->
        record.symbols.any { it == hint } || containsIdentifier(record.content, hint)
    }
    return when {
        request.files.isEmpty() && request.symbols.isEmpty() -> false
        request.files.isNotEmpty() && request.symbols.isNotEmpty() -> fileHit || symbolHit
        request.files.isNotEmpty() -> fileHit
        else -> symbolHit
    }
}

private fun memoryScore(record: MemoryRecord, queryTerms: Set<String>, request: MemoryRecallRequest): Double {
    val contentTerms = terms(record.content)
    val overlap = queryTerms.count { it in contentTerms }
    var score = overlap.toDouble()
    if (anchored(record, request)) score += 4.0
    if (record.kind == MemoryKind.PROCEDURAL) score += 0.1
    return score
}
