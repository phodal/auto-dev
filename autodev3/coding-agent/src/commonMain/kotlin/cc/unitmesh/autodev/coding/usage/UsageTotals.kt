package cc.unitmesh.autodev.coding.usage

import cc.unitmesh.autodev.coding.session.message
import cc.unitmesh.autodev.coding.session.text
import cc.unitmesh.autodev.coding.session.type
import kotlinx.serialization.json.*

private val components = listOf("input", "output", "cacheRead", "cacheWrite")
private val splits = listOf("cacheWrite1h", "reasoning", "imageOutput")
private fun JsonObject.tokens(key: String) = text(key)?.toLongOrNull() ?: 0L
private fun JsonObject?.amount(key: String) = this?.text(key)?.toDoubleOrNull() ?: 0.0

/** A tool result without its own usage inherits the nested calls' usage unchanged. */
fun combineUsage(first: JsonObject?, second: JsonObject): JsonObject {
    if (first == null) return second
    val left = first["cost"] as? JsonObject
    val right = second["cost"] as? JsonObject
    return buildJsonObject {
        for (key in components + "totalTokens") put(key, first.tokens(key) + second.tokens(key))
        for (key in splits) {
            if (key in first || key in second) put(key, first.tokens(key) + second.tokens(key))
        }
        putJsonObject("cost") {
            for (key in components + "total") put(key, left.amount(key) + right.amount(key))
            put("totalFromProvider", left?.get("totalFromProvider") == JsonPrimitive(true) &&
                right?.get("totalFromProvider") == JsonPrimitive(true))
        }
    }
}

data class SessionTokens(val input: Long, val output: Long, val cacheRead: Long, val cacheWrite: Long) {
    val total: Long get() = input + output + cacheRead + cacheWrite
}

class UsageTotals(
    var input: Long = 0,
    var output: Long = 0,
    var cacheRead: Long = 0,
    var cacheWrite: Long = 0,
    var cost: Double = 0.0,
) {
    fun add(usage: JsonObject) {
        input += usage.tokens("input")
        output += usage.tokens("output")
        cacheRead += usage.tokens("cacheRead")
        cacheWrite += usage.tokens("cacheWrite")
        cost += (usage["cost"] as? JsonObject).amount("total")
    }

    fun tokens() = SessionTokens(input, output, cacheRead, cacheWrite)
}

data class UsageCostBreakdownEntry(val key: String, val cost: Double, val tokens: Long)

// Select each charge once. Nested calls are already included in the tool result.
internal fun JsonObject.billableUsage(): JsonObject? {
    val source = when (type) {
        "usage", "branch_summary", "compaction" -> this
        "message" -> message?.takeIf { it.text("role") == "assistant" || it.text("role") == "toolResult" }
        else -> null
    }
    return source?.get("usage") as? JsonObject
}

private fun JsonObject.costKey(): String {
    if (type == "usage") return "${text("provider")}/${text("model")}"
    val assistant = message
    if (type != "message" || assistant?.text("role") != "assistant") return "Tools/summaries"
    return "${assistant.text("provider")}/${assistant.text("responseModel") ?: assistant.text("model")}"
}

fun getUsageCostBreakdown(entries: List<JsonObject>): List<UsageCostBreakdownEntry> {
    val totals = linkedMapOf<String, UsageTotals>()
    for (entry in entries) {
        val usage = entry.billableUsage() ?: continue
        totals.getOrPut(entry.costKey()) { UsageTotals() }.add(usage)
    }
    return totals.map { (key, value) -> UsageCostBreakdownEntry(key, value.cost, value.tokens().total) }
        .filter { it.cost > 0 || it.tokens > 0 }
        .sortedByDescending { it.cost }
}
