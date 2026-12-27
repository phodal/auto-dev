package cc.unitmesh.autodev.ai.catalog

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.objects
import kotlinx.serialization.json.*

private const val TOKENS_PER_MILLION = 1_000_000.0

private fun JsonObject.number(key: String): Double? = (get(key) as? JsonPrimitive)?.doubleOrNull

/** Compute the cost from token usage, preserving extra fields from any existing cost object. */
fun calculateCost(model: Model, usage: JsonObject): JsonObject =
    calculateCost(model, usage, multiplier = 1.0)

/** Scale the catalog components first. A validated provider bill replaces only the total. */
internal fun calculateCost(
    model: Model,
    usage: JsonObject,
    multiplier: Double,
    reportedTotal: Double? = null,
): JsonObject {
    val base = model.fields["cost"] as? JsonObject ?: JsonObject(emptyMap())
    val input = usage.number("input") ?: 0.0
    val output = usage.number("output") ?: 0.0
    val cacheRead = usage.number("cacheRead") ?: 0.0
    val cacheWrite = usage.number("cacheWrite") ?: 0.0
    val longWrite = usage.number("cacheWrite1h") ?: 0.0
    val promptTokens = input + cacheRead + cacheWrite

    var rates = base
    var matchedThreshold = -1.0
    for (tier in base.objects("tiers")) {
        val threshold = tier.number("inputTokensAbove") ?: continue
        if (promptTokens > threshold && threshold > matchedThreshold) {
            rates = tier
            matchedThreshold = threshold
        }
    }

    val inputRate = rates.number("input") ?: 0.0
    val imageRate = base.number("imageOutput")
    val imageTokens = if (imageRate == null) 0.0 else minOf(output, usage.number("imageOutput") ?: output)
    val inputCost = (inputRate / TOKENS_PER_MILLION) * input * multiplier
    val outputCost = ((rates.number("output") ?: 0.0) * (output - imageTokens) +
        (imageRate ?: 0.0) * imageTokens) / TOKENS_PER_MILLION * multiplier
    val readCost = ((rates.number("cacheRead") ?: 0.0) / TOKENS_PER_MILLION) * cacheRead * multiplier
    val writeCost = ((rates.number("cacheWrite") ?: 0.0) * (cacheWrite - longWrite) +
        inputRate * 2 * longWrite) / TOKENS_PER_MILLION * multiplier
    return buildJsonObject {
        (usage["cost"] as? JsonObject)?.forEach { (key, value) -> put(key, value) }
        put("input", inputCost)
        put("output", outputCost)
        put("cacheRead", readCost)
        put("cacheWrite", writeCost)
        put("total", reportedTotal ?: (inputCost + outputCost + readCost + writeCost))
        put("totalFromProvider", reportedTotal != null)
    }
}
