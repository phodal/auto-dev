package cc.unitmesh.autodev.ai.provider

import kotlinx.serialization.json.*

// Upstream charges are additional only when the caller supplied the upstream key.
internal fun JsonObject.reportedCost(): Double? {
    fun JsonObject.amount(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }
        ?.doubleOrNull?.takeIf { it.isFinite() && it >= 0 }
    val billed = amount("cost") ?: return null
    if (get("is_byok") == JsonPrimitive(false)) return billed
    if (get("is_byok") != JsonPrimitive(true)) return null
    val details = get("cost_details") as? JsonObject ?: return null
    val upstream = if (details["upstream_inference_cost"] == JsonNull) {
        val prompt = details.amount("upstream_inference_prompt_cost") ?: return null
        val completion = details.amount("upstream_inference_completions_cost") ?: return null
        prompt + completion
    } else details.amount("upstream_inference_cost") ?: return null
    return (billed + upstream).takeIf { it.isFinite() }
}
