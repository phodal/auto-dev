package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.catalog.calculateCost
import kotlinx.serialization.json.*
import kotlin.math.floor

internal const val MINIMUM_CACHE_SAVING = 0.05

internal data class CacheDecision(
    val idle: Boolean,
    val warmCost: Double,
    val missCost: Double,
    val available: Boolean,
) {
    val continuationProbability = if (idle) 0.15 else 1.0
    val savings = continuationProbability * missCost - warmCost
    val action = if (available && savings >= MINIMUM_CACHE_SAVING) "warm" else "stop"
}

/** A one-token replay must keep the original thinking budget and finish before the cache expires. */
internal fun Model.canReplayCache(reasoning: Boolean): Boolean =
    !reasoning || api != "anthropic-messages" ||
        (fields["compat"] as? JsonObject)?.get("forceAdaptiveThinking") == JsonPrimitive(true)

internal fun Model.cacheLifetimeMs(retention: String): Double? {
    if (retention != "short" && retention != "long") return null
    val tier = (fields["promptCache"] as? JsonObject)?.get(retention)
    return (tier as? JsonPrimitive)?.doubleOrNull?.times(1000.0)?.takeIf { it.isFinite() && it > 10_000 }
}

internal class CacheSchedule(val model: Model, lifetimeMs: Double, private val startedAt: Double) {
    private val delay = floor(minOf(lifetimeMs * 0.9, lifetimeMs - 10_000)).coerceAtLeast(1.0)
    private val margin = floor((lifetimeMs - delay) / 2)
    var idle = false
    var nextAt = startedAt + delay
        private set

    fun reschedule(now: Double) { nextAt = now + delay }

    fun expired(now: Double): String? {
        val end = startedAt + if (idle) 1_800_000 else 3_600_000
        return when {
            now > nextAt + margin -> "cache refresh deadline missed"
            now >= end || nextAt > end ->
                if (idle) "30-minute idle safety limit reached" else "one-hour safety limit reached"
            else -> null
        }
    }

    fun evaluate(promptTokens: Double): CacheDecision {
        fun price(key: String, output: Int = 0) = calculateCost(model, buildJsonObject {
            put(key, promptTokens)
            put("output", output)
        }).getValue("total").jsonPrimitive.double
        val rate = (model.fields["cost"] as? JsonObject)?.get("cacheWrite") as? JsonPrimitive
        val miss = price(if ((rate?.doubleOrNull ?: 0.0) > 0.0) "cacheWrite" else "input")
        val hit = price("cacheRead")
        return CacheDecision(idle, price("cacheRead", 1), maxOf(0.0, miss - hit),
            promptTokens > 0.0 && (hit > 0.0 || miss > 0.0))
    }
}
