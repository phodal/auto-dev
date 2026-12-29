package cc.unitmesh.autodev.coding.compaction

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.session.*
import kotlinx.serialization.json.JsonObject

data class BranchPreparation(val messages: List<JsonObject>, val fileOps: FileOperations, val totalTokens: Int)

data class CollectedEntries(val entries: List<JsonObject>, val commonAncestorId: String?)

fun collectEntriesForBranchSummary(session: SessionManager, oldLeafId: String?, newLeafId: String?) =
    collectBranch(oldLeafId, newLeafId) { session.getBranch(it) }

internal fun collectBranch(
    oldLeafId: String?, newLeafId: String?, branch: (String) -> List<JsonObject>,
): CollectedEntries {
    if (oldLeafId == null) return CollectedEntries(emptyList(), null)
    val old = branch(oldLeafId)
    val next = newLeafId?.let(branch).orEmpty()
    var shared = 0
    while (shared < minOf(old.size, next.size) && old[shared].entryId == next[shared].entryId) shared++
    return CollectedEntries(old.drop(shared), old.getOrNull(shared - 1)?.entryId)
}

fun prepareBranchEntries(entries: List<JsonObject>, tokenBudget: Int = 0): BranchPreparation {
    val ops = FileOperations()
    val edits = mutableMapOf<String, JsonObject>()
    for (entry in entries) {
        when (entry.type) {
            "branch_summary" -> ops.inherit(entry)
            "context_edit" -> entry.text("targetId")?.let { edits[it] = entry }
        }
    }
    val messages = mutableListOf<JsonObject>()
    var total = 0L
    for (entry in entries.asReversed()) {
        // A compaction may also carry a system checkpoint. Only take its summary.
        val message = projectContextEntry(entry, edits[entry.entryId]).lastOrNull() ?: continue
        if (message.text("role") == "toolResult") continue
        extractFileOpsFromMessage(message, ops)
        val size = estimateTokens(message)
        val overflow = tokenBudget > 0 && total + size > tokenBudget
        val summary = entry.type == "branch_summary" || entry.type == "compaction"
        if (overflow && (!summary || total >= tokenBudget * 0.9)) break
        messages.add(message)
        total += size
        if (overflow) break
    }
    messages.reverse()
    return BranchPreparation(messages, ops, total.tokens())
}

data class BranchSummary(val summary: String, val usage: JsonObject?, val details: CompactionDetails)

suspend fun generateBranchSummary(
    entries: List<JsonObject>,
    summarizer: Summarizer,
    signal: AbortSignal = AbortSignal(),
    tokenBudget: Int = 0,
    customInstructions: String? = null,
    replaceInstructions: Boolean = false,
): BranchSummary {
    signal.checkActive()
    val (messages, ops) = prepareBranchEntries(entries, tokenBudget)
    val files = computeFileLists(ops)
    if (messages.isEmpty()) return BranchSummary("No content to summarize", null, files)
    val instructions = if (replaceInstructions && !customInstructions.isNullOrEmpty()) customInstructions
        else "Summarize this branch for when the user returns. " + CHECKPOINT + focus(customInstructions)
    val prompt = "<conversation>\n" + serializeConversation(messages) + "\n</conversation>\n\n" + instructions
    val result = requestSummary(summarizer, prompt, signal, "Branch summarization")
    val preamble = "The user explored a different conversation branch before returning here.\nSummary of that exploration:\n\n"
    val suffix = formatFileOperations(files.readFiles, files.modifiedFiles)
    return BranchSummary(preamble + result.text + suffix, result.usage, files)
}
