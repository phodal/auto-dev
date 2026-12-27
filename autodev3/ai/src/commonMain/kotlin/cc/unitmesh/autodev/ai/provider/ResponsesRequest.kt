package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.estimate.buildBaseOptions
import cc.unitmesh.autodev.ai.estimate.resolveSamplingParams
import cc.unitmesh.autodev.ai.identity.ClientIdentityTarget
import cc.unitmesh.autodev.ai.identity.getIdentityHeaders
import kotlinx.serialization.json.*

/** Provider-specific options are resolved per request. No credentials go into the transcript. */
internal class ResponsesRequest(private val request: ModelRequest, private val simple: Boolean = true) {
    private val model = request.model
    private val options = request.options
    private val history = ResponsesHistory(request)
    private val compat = history.compat
    private val key = options.string("apiKey")?.takeIf { it.isNotBlank() }
    private val signIn = model.provider == "openai" && model.fields.string("baseUrl") == "https://api.openai.com/v1" &&
        key != null && !key.startsWith("sk-")
    private val cache = options.string("cacheRetention") ?: "short"
    private val session = request.sessionId?.takeIf { cache != "none" && it.isNotEmpty() }
    private val levels = model.fields["thinkingLevelMap"] as? JsonObject
    private val requested = options.string("reasoningEffort") ?: request.thinkingLevel.takeUnless { it == "off" }
    private val effort = requested?.let { levels?.string(it) ?: it }
        ?: options.string("reasoningSummary")?.let { "medium" }
    val updateEffort = effort?.takeIf { !signIn && requested != null && compat.enabled("supportsMidConvoEffort") }

    val grammarProperties get() = history.grammarProperties

    fun http(): ChatHttpRequest {
        val base = requireNotNull(model.fields.string("baseUrl")).trimEnd('/')
        require(base.isNotBlank())
        val prompt = history.prompt(updateEffort)
        val payload = buildJsonObject {
            put("model", model.id)
            put("input", prompt.input)
            put("stream", true)
            put("store", false)
            if (prompt.tools.isNotEmpty()) put("tools", prompt.tools)
            options["toolChoice"]?.let { put("tool_choice", it) }
            options["serviceTier"]?.let { put("service_tier", it) }
            if (session != null && compat.string("promptCacheKeyMode") != "disabled") {
                put("prompt_cache_key", session.responsesText(64))
            }
            if (!signIn) {
                val long = cache == "long" && compat.enabled("supportsLongCacheRetention", true)
                if (compat.enabled("supportsExplicitPromptCacheMode")) {
                    if (cache == "none") putJsonObject("prompt_cache_options") { put("mode", "explicit") }
                    if (long) putJsonObject("prompt_cache_options") { put("ttl", "30m") }
                } else if (long) put("prompt_cache_retention", "24h")

                if (compat.enabled("supportsMaxOutputTokens", true)) {
                    val resolved = if (simple) request.buildBaseOptions() else options
                    resolved.string("maxTokens")?.toIntOrNull()?.takeIf { it > 0 }?.let {
                        put("max_output_tokens", maxOf(16, it))
                    }
                }
                options["temperature"]?.let { put("temperature", it) }
            }
            if (model.fields.enabled("reasoning")) {
                if (effort != null) putJsonObject("reasoning") {
                    put("effort", if (updateEffort != null) "medium" else effort)
                    put("summary", options.string("reasoningSummary") ?: "auto")
                } else if (model.provider != "github-copilot" && levels?.get("off") != JsonNull) {
                    putJsonObject("reasoning") { put("effort", levels?.string("off") ?: "none") }
                }
                if (effort != null || model.provider == "xai") putJsonArray("include") {
                    add("reasoning.encrypted_content")
                }
            }
            val sampling = resolveSamplingParams(
                model, requested ?: effort ?: "off", options["samplingParams"] as? JsonObject
            )
            for ((name, value) in sampling.orEmpty()) {
                // Preserve stateless replay, selected capabilities and credential isolation.
                require(name !in reservedFields)
                put(name, value)
            }
        }
        return ChatHttpRequest("$base/responses", headers(base), payload.toString())
    }

    private fun headers(base: String): Map<String, String> = buildMap {
        val target = ClientIdentityTarget(model.provider, base)
        getIdentityHeaders(target, options["identity"] as? JsonObject).forEach { (name, value) -> put(name.lowercase(), value) }
        put("content-type", "application/json")
        put("accept", "text/event-stream")
        key?.let { put("authorization", "Bearer $it") }
        fun merge(source: JsonObject) {
            for ((name, value) in (source["headers"] as? JsonObject).orEmpty()) {
                if (value == JsonNull) remove(name.lowercase()) else put(name.lowercase(), value.jsonPrimitive.content)
            }
        }
        merge(model.fields)
        if (session != null) {
            val format = compat.string("sessionAffinityFormat")
                ?: if (model.provider == "openrouter" || "openrouter.ai" in base) "openrouter" else "openai"
            if (format == "openrouter") put("x-session-id", session)
            else {
                if (format == "openai") put("session-id", session)
                put("x-client-request-id", session)
            }
        }
        merge(options)
        require(all { (name, value) ->
            name.isNotBlank() && name.none { it <= ' ' || it == ':' } && value.none { it == '\r' || it == '\n' }
        })
    }

    private companion object {
        val reservedFields = setOf(
            "model", "messages", "input", "instructions", "tools", "stream", "store", "apiKey", "headers",
            "authorization", "previous_response_id", "conversation", "background"
        )
    }
}

/** Both wire protocols replay the same transcript. Only tool defaults and effort baselines differ. */
internal class ResponsesHistory(private val request: ModelRequest) {
    val compat = request.model.fields["compat"] as? JsonObject ?: JsonObject(emptyMap())
    val grammarProperties by lazy {
        // Removed tools may still have calls in replayable history.
        val tools = when {
            !compat.enabled("supportsOpenAIGrammarTools") -> emptyMap()
            !compat.enabled("supportsMidConvoSystemMessages") -> Transcript.tools(request.messages)
            else -> request.messages.filter { it.role == "system" }.flatMap { it.fields.objects("toolsAdded") }
                .associateBy { it.getValue("name").jsonPrimitive.content }
        }
        tools.mapNotNull { (name, tool) ->
            tool.responsesGrammar()?.let { name to it.property }
        }.toMap()
    }

    fun prompt(updateEffort: String?, codex: Boolean = false): ResponsesPrompt {
        val promptOptions = buildJsonObject {
            for (key in listOf("supportsMidConvoSystemMessages", "supportsAdditionalTools", "supportsToolSearch")) {
                put(key, compat.enabled(key))
            }
            putJsonObject("toolOptions") {
                put("supportsStrictMode", compat.enabled("supportsStrictMode", codex))
                put("supportsOpenAIGrammarTools", compat.enabled("supportsOpenAIGrammarTools"))
                if (codex) put("strict", JsonNull)
            }
            updateEffort?.let { put("configurationUpdateEffort", it) }
            if (codex) put("effortBaseline", "initial")
        }
        return responsesPrompt(request.model, request.messages, promptOptions, grammarProperties)
    }
}

/** Remove lone surrogates and count Unicode code points when limiting cache keys. */
internal fun String.responsesText(limit: Int = Int.MAX_VALUE): String {
    if (length <= limit && none { it.isSurrogate() }) return this
    val source = this
    return buildString {
        var index = 0
        var count = 0
        while (index < source.length && count < limit) {
            val c = source[index++]
            if (c.isHighSurrogate() && source.getOrNull(index)?.isLowSurrogate() == true) {
                append(c)
                append(source[index++])
            } else if (c.isSurrogate()) continue
            else append(c)
            count++
        }
    }
}
