package cc.unitmesh.autodev.coding.compaction

import cc.unitmesh.autodev.coding.session.*
import kotlinx.serialization.json.*

data class CutPointResult(
    val firstKeptEntryIndex: Int,
    val turnStartIndex: Int = -1,
    val isSplitTurn: Boolean = turnStartIndex >= 0,
)

data class CompactionPreparation(
    val firstKeptEntryId: String,
    val messagesToSummarize: List<JsonObject>,
    val turnPrefixMessages: List<JsonObject>,
    val tokensBefore: Int,
    val previousSummary: String?,
    val fileOps: FileOperations,
    val settings: CompactionSettings,
) {
    val isSplitTurn get() = turnPrefixMessages.isNotEmpty()
}

private val turnRoles = setOf("user", "custom", "bashExecution", "branchSummary", "compactionSummary")

private fun ProjectedSessionEntry.startsTurn() =
    sourceEntry.type != "compaction" && messages.any { it.text("role") in turnRoles }

private fun raw(entry: JsonObject) = ProjectedSessionEntry(entry, sessionEntryToContextMessages(entry))

fun findTurnStartIndex(entries: List<JsonObject>, entryIndex: Int, startIndex: Int): Int =
    (entryIndex downTo startIndex).firstOrNull { raw(entries[it]).startsTurn() } ?: -1

fun findCutPoint(
    entries: List<JsonObject>, startIndex: Int, endIndex: Int, keepRecentTokens: Int,
): CutPointResult = cut(entries.subList(startIndex, endIndex).map(::raw), keepRecentTokens, false, startIndex)

// Only a closed suffix of omitted attempts can move the cut past the latest input.
// In particular, metadata after a pending request must never consume that request.
private fun recoverySuffix(suffix: List<ProjectedSessionEntry>): Boolean {
    val omitted = mutableSetOf<String>()
    var assistant = false
    for ((source, messages) in suffix) {
        if (source.type == "compaction" || messages.isNotEmpty()) return false
        if (sessionEntryToContextMessages(source).isEmpty()) continue
        omitted.add(source.entryId)
        if (source.message?.text("role") == "assistant") assistant = true
    }
    return assistant && suffix.none { (source) ->
        source.type == "context_edit" && source["replacement"] != JsonNull && source.text("targetId") !in omitted
    }
}

private fun cut(
    entries: List<ProjectedSessionEntry>, budget: Int, projected: Boolean, offset: Int = 0,
): CutPointResult {
    val candidates = entries.indices.filter { i ->
        val entry = entries[i]
        entry.startsTurn() || (entry.sourceEntry.type != "compaction" && entry.messages.any { it.text("role") == "assistant" })
    }
    if (candidates.isEmpty()) return CutPointResult(offset)

    var keep = candidates.first()
    var total = 0L
    for (i in entries.indices.reversed()) {
        val size = entries[i].messages.sumOf { estimateTokens(it).toLong() }
        if (size == 0L) continue
        total += size
        if (total < budget) continue
        // Oversized trailing results must stay with their preceding assistant call.
        keep = candidates.firstOrNull { it >= i } ?: candidates.last()
        if (projected && recoverySuffix(entries.subList(keep + 1, entries.size))) keep++
        break
    }
    while (keep > 0) {
        val previous = entries[keep - 1]
        if (previous.sourceEntry.type == "compaction" || previous.messages.isNotEmpty()) break
        keep--
    }
    val turn = if (entries[keep].startsTurn()) null else (keep downTo 0).firstOrNull { entries[it].startsTurn() }
    return CutPointResult(keep + offset, turn?.plus(offset) ?: -1)
}

fun prepareCompaction(
    pathEntries: List<JsonObject>,
    settings: CompactionSettings = DEFAULT_COMPACTION_SETTINGS,
): CompactionPreparation? {
    if (pathEntries.lastOrNull()?.type == "compaction") return null
    val projection = buildSessionProjection(pathEntries)
    return prepare(projection, settings, estimateProjectedContextTokens(projection, pathEntries).tokens)
}

internal fun prepare(projection: SessionProjection, settings: CompactionSettings, tokens: Int): CompactionPreparation? {
    val all = projection.entries
    val previous = all.firstOrNull()?.sourceEntry?.takeIf { it.type == "compaction" }
    val entries = if (previous == null) all else all.subList(1, all.size)
    val point = cut(entries, settings.keepRecentTokens, true)
    val keep = point.firstKeptEntryIndex
    val firstId = entries.getOrNull(keep)?.sourceEntry?.text("id")?.takeIf { it.isNotEmpty() } ?: return null
    val end = if (point.isSplitTurn) point.turnStartIndex else keep
    fun conversation(from: Int, until: Int) = entries.subList(from, until)
        .filter { it.sourceEntry.type != "compaction" }
        .flatMap { it.messages }.filter { it.text("role") != "system" }

    val history = conversation(0, end)
    val prefix = conversation(end, keep)
    if (history.isEmpty() && prefix.isEmpty()) return null
    val ops = FileOperations()
    previous?.let { ops.inherit(it) }
    history.forEach { extractFileOpsFromMessage(it, ops) }
    prefix.forEach { extractFileOpsFromMessage(it, ops) }
    return CompactionPreparation(firstId, history, prefix, tokens, previous?.text("summary"), ops, settings)
}
