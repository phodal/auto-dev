package cc.unitmesh.autodev.coding.usage

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.objects
import cc.unitmesh.autodev.coding.compaction.calculateContextTokens
import cc.unitmesh.autodev.coding.compaction.estimateProjectedContextTokens
import cc.unitmesh.autodev.coding.compaction.estimateTokens
import cc.unitmesh.autodev.coding.compaction.tokens
import cc.unitmesh.autodev.coding.session.*
import kotlinx.serialization.json.JsonObject

data class ContextUsage(val tokens: Int?, val contextWindow: Int, val percent: Double?)

data class SessionStats(
    val sessionFile: String?,
    val sessionId: String,
    val userMessages: Int,
    val assistantMessages: Int,
    val toolCalls: Int,
    val toolResults: Int,
    val totalMessages: Int,
    val tokens: SessionTokens,
    val cost: Double,
    val contextUsage: ContextUsage?,
)

/** Estimate the size after compaction, ignoring usage captured before the summary. */
fun estimateMessagesTokens(messages: List<Message>): Int =
    messages.sumOf { estimateTokens(it.fields).toLong() }.tokens()

/** Pass the effective model's context window, including any routing override. */
fun getContextUsage(manager: SessionManager, contextWindow: Int?): ContextUsage? =
    contextUsage(contextWindow) { manager.getBranch() }

internal fun contextUsage(contextWindow: Int?, getBranch: () -> List<JsonObject>): ContextUsage? {
    if (contextWindow == null || contextWindow <= 0) return null
    val branch = getBranch()
    val projected = projection(branch)
    val checkpoint = branch.indexOfLast { it.type == "compaction" }
    if (checkpoint >= 0) {
        // Kept messages follow the summary in the projection but precede it in the log.
        val newer = branch.subList(checkpoint + 1, branch.size).mapTo(mutableSetOf()) { it.entryId }
        val hasUsage = projected.entries.any { entry ->
            entry.sourceEntry.entryId in newer && entry.messages.any { message ->
                message.text("role") == "assistant" && message.text("stopReason") !in listOf("aborted", "error") &&
                    (message["usage"] as? JsonObject)?.let { calculateContextTokens(it) > 0 } == true
            }
        }
        if (!hasUsage) return ContextUsage(null, contextWindow, null)
    }
    val tokens = estimateProjectedContextTokens(projected, branch).tokens
    return ContextUsage(tokens, contextWindow, tokens.toDouble() / contextWindow * 100)
}

/** Billing includes all branches and compacted history. Context follows only the active leaf. */
fun getSessionStats(manager: SessionManager, contextWindow: Int? = null, sessionFile: String? = null): SessionStats =
    sessionStats(manager.getEntries(), manager.sessionId, sessionFile, getContextUsage(manager, contextWindow))

internal fun sessionStats(
    entries: List<JsonObject>,
    sessionId: String,
    sessionFile: String?,
    contextUsage: ContextUsage?,
): SessionStats {
    val totals = UsageTotals()
    var users = 0
    var assistants = 0
    var calls = 0
    var results = 0
    var messages = 0
    for (entry in entries) {
        entry.billableUsage()?.let(totals::add)
        if (entry.type != "message") continue
        messages++
        val message = entry.message ?: continue
        when (message.text("role")) {
            "user" -> users++
            "toolResult" -> results++
            "assistant" -> {
                assistants++
                calls += message.objects("content").count { it.type == "toolCall" }
            }
        }
    }
    return SessionStats(sessionFile, sessionId, users, assistants, calls, results, messages,
        totals.tokens(), totals.cost, contextUsage)
}
