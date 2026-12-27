package cc.unitmesh.autodev.ai.estimate

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.Transcript
import cc.unitmesh.autodev.ai.string
import kotlinx.serialization.json.*

data class ContextUsageEstimate(
    val tokens: Int,
    val usageTokens: Int,
    val trailingTokens: Int,
    val lastUsageIndex: Int?,
)

private const val IMAGE_CHARS = 4800L
private val counters = listOf("input", "output", "cacheRead", "cacheWrite")

private fun Long.tokens() = coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

fun calculateContextTokens(usage: JsonObject): Int {
    fun count(key: String) = usage.string(key)?.toLongOrNull()?.coerceIn(0L, Int.MAX_VALUE.toLong()) ?: 0L
    return (count("totalTokens").takeIf { it > 0 } ?: counters.sumOf { count(it) }).tokens()
}

// Round up once per message at 3.5 UTF-16 code units per token.
private fun tokensForChars(chars: Long) = ((2 * chars + 6) / 7).tokens()

fun estimateTextTokens(text: String): Int = tokensForChars(text.length.toLong())

fun estimateTextAndImageContentTokens(content: JsonElement): Int {
    if (content is JsonPrimitive) return estimateTextTokens(content.contentOrNull.orEmpty())
    return tokensForChars(content.jsonArray.sumOf { block ->
        val part = block.jsonObject
        if (part.string("type") == "text") part.string("text").orEmpty().length.toLong() else IMAGE_CHARS
    })
}

private fun toolTokens(value: JsonElement?): Int =
    if (value is JsonArray && value.isNotEmpty()) estimateTextTokens(value.toString()) else 0

fun estimateMessageTokens(message: Message): Int = when (message.role) {
    "system" -> estimateTextTokens(Transcript.systemPrompt(listOf(message))) +
        toolTokens(message.fields["toolsAdded"]) + toolTokens(message.fields["toolsRemoved"])
    "user", "toolResult" -> estimateTextAndImageContentTokens(message.content)
    "assistant" -> tokensForChars(message.content.jsonArray.sumOf { block ->
        val part = block.jsonObject
        when (part.string("type")) {
            "text" -> part.string("text").orEmpty().length.toLong()
            "thinking" -> part.string("thinking").orEmpty().length.toLong()
            "toolCall" -> part.string("name").orEmpty().length.toLong() +
                (part["arguments"]?.toString() ?: "undefined").length
            else -> 0L
        }
    })
    else -> 0
}

/** Estimate an already normalized model transcript, including any initial system message. */
fun estimateContextTokens(messages: List<Message>): ContextUsageEstimate {
    var latest = Double.NEGATIVE_INFINITY
    var anchor: Int? = null
    var usageTokens = 0
    for ((index, message) in messages.withIndex()) {
        val timestamp = message.fields.string("timestamp")?.toDoubleOrNull() ?: Double.NaN
        // A newer prefix (such as an inserted summary) invalidates older usage.
        if (message.role == "assistant" && timestamp >= latest &&
            message.stopReason != StopReason.ERROR && message.stopReason != StopReason.ABORTED
        ) {
            val usage = message.fields["usage"] as? JsonObject
            val count = usage?.let(::calculateContextTokens) ?: 0
            if (count > 0) {
                anchor = index
                usageTokens = count
            }
        }
        latest = maxOf(latest, timestamp)
    }

    var trailing = 0L
    for (index in (anchor ?: -1) + 1 until messages.size) {
        trailing += estimateMessageTokens(messages[index])
    }
    return ContextUsageEstimate((usageTokens + trailing).tokens(), usageTokens, trailing.tokens(), anchor)
}
