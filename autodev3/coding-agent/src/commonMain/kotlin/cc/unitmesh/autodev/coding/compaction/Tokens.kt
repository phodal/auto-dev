package cc.unitmesh.autodev.coding.compaction

import cc.unitmesh.autodev.ai.objects
import cc.unitmesh.autodev.coding.session.*
import kotlinx.serialization.json.*

data class CompactionSettings(
    val enabled: Boolean = true,
    val reserveTokens: Int = 16384,
    val keepRecentTokens: Int = 20000,
)

val DEFAULT_COMPACTION_SETTINGS = CompactionSettings()

data class ContextUsageEstimate(
    val tokens: Int,
    val usageTokens: Int,
    val trailingTokens: Int,
    val lastUsageIndex: Int?,
)

fun shouldCompact(contextTokens: Int, contextWindow: Int, settings: CompactionSettings = DEFAULT_COMPACTION_SETTINGS) =
    settings.enabled && contextTokens.toLong() + settings.reserveTokens > contextWindow

internal fun Long.tokens() = coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

fun calculateContextTokens(usage: JsonObject): Int =
    cc.unitmesh.autodev.ai.estimate.calculateContextTokens(usage)

private fun JsonObject.assistantUsage(): JsonObject? {
    if (text("role") != "assistant" || text("stopReason") in listOf("error", "aborted")) return null
    return (get("usage") as? JsonObject)?.takeIf { calculateContextTokens(it) > 0 }
}

fun getLastAssistantUsage(entries: List<JsonObject>): JsonObject? =
    entries.asReversed().firstNotNullOfOrNull { if (it.type == "message") it.message?.assistantUsage() else null }

fun estimateTokens(message: JsonObject): Int {
    val role = message.text("role")
    val chars = when (role) {
        "branchSummary", "compactionSummary" -> message.text("summary").orEmpty().length.toLong()
        "bashExecution" -> if (message.text("excludeFromContext") == "true") 0L
            else message.text("command").orEmpty().length.toLong() + message.text("output").orEmpty().length
        "assistant", "system", "user", "custom", "toolResult" -> {
            var size = message.text("content").orEmpty().length.toLong()
            for (block in message.objects("content")) {
                when (block.type) {
                    "text" -> size += block.text("text").orEmpty().length
                    "image" -> if (role != "assistant") size += 4800
                    "thinking" -> if (role == "assistant") size += block.text("thinking").orEmpty().length
                    "toolCall" -> if (role == "assistant") {
                        size += block.text("name").orEmpty().length
                        size += block["arguments"]?.toString()?.length ?: 0
                    }
                }
            }
            if (role == "system") {
                for (section in (message["sections"] as? JsonObject)?.values.orEmpty()) {
                    size += (section as? JsonPrimitive)?.contentOrNull.orEmpty().length
                }
                size += (message["toolsAdded"] as? JsonArray)?.toString()?.length ?: 0
            }
            size
        }
        else -> 0L
    }
    return ((chars + 3) / 4).tokens()
}

fun estimateContextTokens(messages: List<JsonObject>): ContextUsageEstimate {
    var trailing = 0L
    for (i in messages.indices.reversed()) {
        val usage = messages[i].assistantUsage()
        if (usage != null) {
            val anchor = calculateContextTokens(usage)
            return ContextUsageEstimate((trailing + anchor).tokens(), anchor, trailing.tokens(), i)
        }
        trailing += estimateTokens(messages[i])
    }
    return ContextUsageEstimate(trailing.tokens(), 0, trailing.tokens(), null)
}

fun estimateProjectedContextTokens(
    projection: SessionProjection,
    branchEntries: List<JsonObject>,
): ContextUsageEstimate {
    val messages = projection.context.messages
    val estimate = estimateContextTokens(messages)
    val index = estimate.lastUsageIndex
    if (index != null) {
        var offset = 0
        val anchor = projection.entries.firstOrNull {
            offset += it.messages.size
            offset > index
        }?.sourceEntry
        val invalidated = branchEntries.indexOfLast { it.type == "context_edit" || it.type == "compaction" }
        if (anchor != null && branchEntries.indexOfFirst { it.entryId == anchor.entryId } > invalidated) return estimate
    }

    // A later edit or checkpoint invalidates provider usage. Count the active prompt once.
    var total = systemCheckpoint(messages, 0)?.let(::estimateTokens)?.toLong() ?: 0L
    for (message in messages) if (message.text("role") != "system") total += estimateTokens(message)
    return ContextUsageEstimate(total.tokens(), 0, total.tokens(), null)
}
