package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.estimate.clampMaxTokensToContext
import kotlinx.serialization.json.*

/** Resolve request-local capabilities once. The transcript and model remain reusable across providers. */
internal class AnthropicRequest(
    private val request: ModelRequest,
    private val clientOwnsAuth: Boolean,
    simple: Boolean,
) {
    private val model = request.model
    private val options = request.options
    private val compat = model.fields["compat"] as? JsonObject ?: JsonObject(emptyMap())
    private val levels = model.fields["thinkingLevelMap"] as? JsonObject
    private val level = request.thinkingLevel.takeUnless { it == "off" }
    private val enabled = (options["thinkingEnabled"] as? JsonPrimitive)?.booleanOrNull
        ?: if (simple || level != null) (level != null) else null
    private val thinking = model.fields.enabled("reasoning") && enabled == true
    private val disabled = model.fields.enabled("reasoning") && enabled == false && levels?.get("off") != JsonNull
    private val adaptive = compat.enabled("forceAdaptiveThinking")
    private val effort = options.string("effort") ?: level?.let {
        levels?.string(it) ?: when (it) {
            "minimal", "low" -> "low"
            "medium" -> "medium"
            else -> "high"
        }
    }
    val managedEffort = if (compat.enabled("supportsMidConvoEffort") && !disabled) effort ?: "high" else null

    private val retention = options.string("cacheRetention") ?: "short"
    private val cache = if (retention == "none") null else buildJsonObject {
        put("type", "ephemeral")
        if (retention == "long" && compat.enabled("supportsLongCacheRetention", true)) put("ttl", "1h")
    }
    private val fallbacks = compat.objects("allowedFallbackModels")

    fun http(): ChatHttpRequest {
        require(model.api == "anthropic-messages")
        val base = requireNotNull(model.fields.string("baseUrl")).trimEnd('/')
        require(base.isNotBlank())
        val endpoint = if (base.endsWith("/v1")) "$base/messages" else "$base/v1/messages"
        val prompt = AnthropicPrompt(model, request.messages, compat, cache, managedEffort)
        val headers = headers(base, prompt)
        val body = buildJsonObject {
            put("model", model.id)
            put("stream", true)
            put("messages", prompt.messages())
            prompt.system()?.let { put("system", it) }
            val tools = prompt.tools()
            if (tools.isNotEmpty()) put("tools", tools)
            options["toolChoice"]?.let { choice ->
                put("tool_choice", if (choice is JsonPrimitive) buildJsonObject { put("type", choice) } else choice)
            }
            if (!thinking && !compat.enabled("supportsMidConvoEffort") && compat.enabled("supportsTemperature", true)) {
                options["temperature"]?.let { put("temperature", it) }
            }
            val userId = (options["metadata"] as? JsonObject)?.get("user_id")
            if (userId is JsonPrimitive && userId.isString) putJsonObject("metadata") { put("user_id", userId) }
            if (fallbacks.isNotEmpty()) putJsonArray("fallbacks") {
                for (entry in fallbacks) addJsonObject { put("model", entry.getValue("model")) }
            }
            configureThinking()
        }
        return ChatHttpRequest(endpoint, headers, body.toString())
    }

    private fun JsonObjectBuilder.configureThinking() {
        val requested = options.string("maxTokens")?.toIntOrNull()
        // The standalone CLI can supply only an endpoint and a model id.
        val cap = model.fields.string("maxTokens")?.toIntOrNull() ?: requested ?: 8192
        require(cap > 0 && (requested == null || requested > 0))
        val budget = if (thinking && !adaptive && managedEffort == null) thinkingBudget() else 0
        // Simple reasoning levels reserve additional tokens for thinking inside the model's cap.
        val extra = if (level != null) budget else 0
        val ceiling = minOf(cap.toLong(), (requested ?: cap).toLong() + extra).toInt()
        val limit = clampMaxTokensToContext(model, request.messages, ceiling)
        put("max_tokens", limit)
        val display = options.string("thinkingDisplay") ?: "summarized"
        when {
            disabled -> putJsonObject("thinking") { put("type", "disabled") }
            managedEffort != null || (thinking && adaptive) -> {
                putJsonObject("thinking") {
                    put("type", "adaptive")
                    put("display", display)
                    if (managedEffort != null) putJsonObject("block_binding") {
                        put("prefix_mismatch_behavior", "drop_block")
                    }
                }
                val baseline = if (managedEffort == null) effort else "low"
                if (baseline != null) putJsonObject("output_config") { put("effort", baseline) }
            }
            thinking -> putJsonObject("thinking") {
                val available = if (level == null) limit - 1 else limit - 1024
                val tokens = minOf(budget, available)
                require(tokens >= 1024)
                put("type", "enabled")
                put("budget_tokens", tokens)
                put("display", display)
            }
        }
    }

    private fun thinkingBudget(): Int {
        options.string("thinkingBudgetTokens")?.toIntOrNull()?.let { return it }
        val key = when (level) {
            "max", "xhigh" -> "high"
            null -> "minimal"
            else -> level
        }
        return (options["thinkingBudgets"] as? JsonObject)?.string(key)?.toIntOrNull() ?: when (key) {
            "low" -> 2048
            "medium" -> 8192
            "high" -> 16384
            else -> 1024
        }
    }

    private fun headers(base: String, prompt: AnthropicPrompt) = buildMap {
        put("content-type", "application/json")
        put("accept", "text/event-stream")
        put("anthropic-version", "2023-06-01")
        put("anthropic-dangerous-direct-browser-access", "true")
        options.string("apiKey")?.takeIf { it.isNotBlank() }?.let { put("x-api-key", it) }
        val betas = buildList {
            if (prompt.legacyStreaming) add("fine-grained-tool-streaming-2025-05-14")
            if (thinking && !adaptive && options.enabled("interleavedThinking", true)) add("interleaved-thinking-2025-05-14")
            if (fallbacks.isNotEmpty()) add("server-side-fallback-2026-07-01")
            if (compat.enabled("supportsMidConvoEffort")) {
                add("mid-conversation-output-config-2026-07-01")
                add("thinking-binding-controls-2026-08-01")
            }
            if (prompt.inlineTools) add("inline-tools-2026-09-15")
        }
        if (betas.isNotEmpty()) put("anthropic-beta", betas.joinToString(","))
        val router = model.provider == "openrouter" || "openrouter.ai" in base
        val session = request.sessionId
        if (retention != "none" && !session.isNullOrEmpty() && compat.enabled("sendSessionAffinityHeaders", router)) {
            val format = compat.string("sessionAffinityFormat") ?: if (router) "openrouter" else null
            put(if (format == "openrouter") "x-session-id" else "x-session-affinity", session)
        }
        for (source in listOf(model.fields, options)) {
            for ((name, value) in (source["headers"] as? JsonObject).orEmpty()) {
                if (value == JsonNull) remove(name.lowercase()) else put(name.lowercase(), value.jsonPrimitive.content)
            }
        }
        require(clientOwnsAuth || !get("x-api-key").isNullOrBlank() || !get("authorization").isNullOrBlank())
        require(all { (name, value) ->
            name.isNotBlank() && name.none { it <= ' ' || it == ':' } && value.none { it == '\r' || it == '\n' }
        })
    }
}
