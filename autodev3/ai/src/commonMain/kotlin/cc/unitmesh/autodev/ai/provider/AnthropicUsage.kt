package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.serialization.json.*

private fun JsonObject.tokens(key: String) = string(key)?.toLongOrNull()?.coerceAtLeast(0)

/** Both events contain cumulative counters. Gateways may omit previously reported fields. */
internal class AnthropicUsage(private val model: Model) {
    private var input = 0L
    private var output = 0L
    private var read = 0L
    private var write = 0L
    private var longWrite = 0L
    private var reasoning: Long? = null
    private var priceModel = model
    private val router = model.provider == "openrouter" || "openrouter.ai" in model.fields.string("baseUrl").orEmpty()
    var snapshot = emptyUsage()
        private set

    fun start(message: JsonObject) {
        val served = message.string("model")
        if (served != null && served != model.id) {
            val compat = model.fields["compat"] as? JsonObject
            val fallback = compat?.objects("allowedFallbackModels")?.find {
                it.string("provider") == model.provider && it.string("model") == served
            }
            val rates = fallback?.get("cost") as? JsonObject
            if (rates != null) priceModel = Model(JsonObject(model.fields + ("cost" to rates)))
        }
        val usage = message["usage"] as? JsonObject ?: return
        // Only message_delta carries OpenRouter's billed total.
        updateCounts(usage, reportedTotal = null)
    }

    fun update(usage: JsonObject?) {
        if (usage == null) return
        updateCounts(usage, if (router) usage.reportedCost() else null)
    }

    private fun updateCounts(usage: JsonObject, reportedTotal: Double?) {
        input = usage.tokens("input_tokens") ?: input
        output = usage.tokens("output_tokens") ?: output
        read = usage.tokens("cache_read_input_tokens") ?: read
        write = usage.tokens("cache_creation_input_tokens") ?: write
        longWrite = (usage["cache_creation"] as? JsonObject)?.tokens("ephemeral_1h_input_tokens") ?: longWrite
        reasoning = (usage["output_tokens_details"] as? JsonObject)?.tokens("thinking_tokens") ?: reasoning

        snapshot = priceModel.usage(
            input, output, read, write, reasoning,
            cacheWrite1h = minOf(write, longWrite),
            reportedTotal = reportedTotal,
            explicitCostSource = true,
        )
    }
}
