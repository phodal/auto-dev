package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.estimate.effectiveLevel
import kotlinx.serialization.json.*

internal fun ModelRequest.chatLevel(): String {
    val direct = options.string("reasoningEffort")
    val level = direct ?: thinkingLevel
    require(level in listOf("off", "minimal", "low", "medium", "high", "xhigh", "max"))
    return if (direct != null || level == "off") level else effectiveLevel(model, level)
}

private fun ModelRequest.budget(level: String, ceiling: Int?): Int? {
    if (ceiling == null || ceiling <= 1024 || level == "off") return null
    val key = if (level == "xhigh" || level == "max") "high" else level
    val custom = options["thinkingBudgets"] as? JsonObject
    val requested = custom?.string(key)?.toIntOrNull() ?: when (key) {
        "minimal" -> 1024
        "low" -> 2048
        "medium" -> 8192
        else -> 16384
    }
    return minOf(requested, ceiling - 1024).takeIf { it > 0 }
}

private val privateKeys = setOf(
    "apikey", "xapikey", "authorization", "headers", "env", "password", "secret", "accesstoken", "token", "cookie"
)

private fun template(values: JsonObject?, enabled: Boolean, effort: String?, budget: Int?) = buildJsonObject {
    for ((key, value) in values.orEmpty()) {
        require(key.lowercase().replace("_", "").replace("-", "") !in privateKeys)
        if (value is JsonPrimitive) put(key, value)
        if (value !is JsonObject || (!enabled && value.chatFlag("omitWhenOff"))) continue
        when (value.string("\$var")) {
            "thinking.enabled" -> put(key, enabled)
            "thinking.effort" -> effort?.let { put(key, it) }
            "thinking.budget" -> budget?.let { put(key, it) }
        }
    }
}

internal fun JsonObjectBuilder.chatThinking(request: ModelRequest, compat: JsonObject, level: String, ceiling: Int?) {
    if (!request.model.fields.chatFlag("reasoning")) return
    val enabled = level != "off"
    val mapping = (request.model.fields["thinkingLevelMap"] as? JsonObject)?.get(level)
    val mapped = (mapping as? JsonPrimitive)?.takeIf { it.isString }?.content
    val effort = mapped ?: level.takeIf { enabled }
    val explicit = effort.takeUnless { mapping == JsonNull }
    val budget = request.budget(level, ceiling)
    val format = compat.string("thinkingFormat")
    var topLevel = effort
    when (format) {
        "deepseek", "ant-ling", "zai" -> {
            val zai = format == "zai"
            if (enabled || zai || mapping != JsonNull) putJsonObject("thinking") {
                put("type", if (enabled) "enabled" else "disabled")
                if (enabled && zai) put("clear_thinking", false)
            }
            topLevel = if (!enabled) null else if (zai) explicit else effort
        }
        "qwen", "together" -> {
            if (format == "qwen") put("enable_thinking", enabled)
            else putJsonObject("reasoning") { put("enabled", enabled) }
            if (!enabled) topLevel = null
        }
        "qwen-chat-template" -> {
            putJsonObject("chat_template_kwargs") {
                put("enable_thinking", enabled)
                put("preserve_thinking", true)
            }
            topLevel = null
        }
        "baseten", "chat-template" -> {
            val baseten = format == "baseten"
            val source = compat[if (baseten) "chatTemplateArgs" else "chatTemplateKwargs"] as? JsonObject
            val args = template(source, enabled, explicit, budget)
            if (args.isNotEmpty()) put(if (baseten) "chat_template_args" else "chat_template_kwargs", args)
            topLevel = if (baseten) explicit else null
        }
        "openrouter", "string-thinking" -> {
            if (enabled || mapping != JsonNull) {
                if (format == "openrouter") putJsonObject("reasoning") { put("effort", effort ?: "none") }
                else put("thinking", effort ?: "none")
            }
            topLevel = null
        }
    }
    if (compat.chatFlag("supportsReasoningEffort")) topLevel?.let { put("reasoning_effort", it) }
    val field = compat.string("thinkingTokenBudgetField")
        ?: "thinking_token_budget".takeIf { compat.chatFlag("supportsThinkingTokenBudget") }
    if (field != null && budget != null) {
        require(field in listOf("thinking_token_budget", "thinking_budget", "thinking_budget_tokens"))
        put(field, budget)
    }
}
