package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.ai.contentText
import cc.unitmesh.autodev.coding.compaction.*
import cc.unitmesh.autodev.coding.session.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

data class TreeNavigationTarget(val newLeafId: String?, val editorText: String? = null)

/** Returning to a user input puts the text back in the editor without submitting it again. */
fun resolveTreeNavigationTarget(entry: JsonObject): TreeNavigationTarget {
    val source = when {
        entry.type == "message" && entry.message?.text("role") == "user" -> entry.message
        entry.type == "custom_message" -> entry
        else -> null
    } ?: return TreeNavigationTarget(entry.entryId)
    return TreeNavigationTarget(entry.text("parentId"), contentText(source["content"] ?: JsonArray(emptyList()), ""))
}

data class NavigationOptions(
    val summarize: Boolean = false,
    val customInstructions: String? = null,
    val replaceInstructions: Boolean = false,
    val label: String? = null,
    val tokenBudget: Int = 0,
    // Resolve a virtual model only after a host has declined to supply or cancel the summary.
    val resolveTokenBudget: (suspend () -> Int)? = null
)

data class TreePreparation(
    val targetId: String,
    val oldLeafId: String?,
    val commonAncestorId: String?,
    val entriesToSummarize: List<JsonObject>,
    val options: NavigationOptions
)

data class NavigationSummary(val summary: String, val details: JsonElement? = null, val usage: JsonObject? = null)

data class TreeDecision(
    val cancel: Boolean = false,
    val summary: NavigationSummary? = null,
    val customInstructions: String? = null,
    val replaceInstructions: Boolean? = null,
    val label: String? = null
)

data class NavigationResult(
    val editorText: String? = null,
    val cancelled: Boolean = false,
    val aborted: Boolean = false,
    val summaryEntry: JsonObject? = null,
    val changed: Boolean = false
)

internal suspend fun SessionManager.navigate(
    targetId: String,
    options: NavigationOptions,
    summarizer: Summarizer?,
    signal: AbortSignal,
    prepare: suspend (TreePreparation) -> TreeDecision
): NavigationResult {
    val target = requireNotNull(getEntry(targetId)) { "Entry $targetId not found" }
    val (destination, editor) = resolveTreeNavigationTarget(target)
    val old = leafId
    if (targetId == old && destination == old) return NavigationResult()
    val (abandoned, common) = collectEntriesForBranchSummary(this, old, destination)
    val decision: TreeDecision
    val summary: NavigationSummary?
    try {
        signal.checkActive()
        decision = prepare(TreePreparation(targetId, old, common, abandoned, options))
        if (decision.cancel) return NavigationResult(cancelled = true)
        summary = when {
            !options.summarize -> null
            decision.summary != null -> decision.summary
            abandoned.isEmpty() -> null
            else -> {
                val result = generateBranchSummary(
                    abandoned, requireNotNull(summarizer) { "No model available for summarization" },
                    signal, options.resolveTokenBudget?.invoke() ?: options.tokenBudget,
                    decision.customInstructions ?: options.customInstructions,
                    decision.replaceInstructions ?: options.replaceInstructions
                )
                NavigationSummary(result.summary, result.details.toJson(), result.usage)
            }
        }
        signal.checkActive()
    } catch (failure: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (!signal.aborted) throw failure
        return NavigationResult(cancelled = true, aborted = true)
    }

    // Do not move the leaf or append anything until the summary and all hooks have succeeded.
    check(old == leafId) { "Session changed during tree navigation" }
    val summaryId = when {
        summary != null && summary.summary.isNotEmpty() ->
            branchWithSummary(destination, summary.summary, summary.details, decision.summary != null, summary.usage)
        else -> {
            if (destination == null) resetLeaf() else branch(destination)
            null
        }
    }
    (decision.label ?: options.label)?.takeIf { it.isNotEmpty() }?.let { appendLabelChange(summaryId ?: targetId, it) }
    return NavigationResult(editorText = editor, summaryEntry = summaryId?.let(::getEntry), changed = true)
}
