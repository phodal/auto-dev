package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.serialization.json.*

internal fun Model.chatHost(): String = fields.string("baseUrl").orEmpty().substringAfter("://")
    .substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@').substringBefore(':').lowercase()

internal fun Model.chatCompat(overrides: JsonObject? = null): JsonObject {
    val host = chatHost()
    fun at(domain: String) = host == domain || host.endsWith(".$domain")
    val zai = provider in listOf("zai", "zai-coding-cn") || at("api.z.ai") || at("open.bigmodel.cn")
    val together = provider == "together" || at("api.together.ai") || at("api.together.xyz")
    val moonshot = provider in listOf("moonshotai", "moonshotai-cn") || host.startsWith("api.moonshot.")
    val router = provider == "openrouter" || at("openrouter.ai")
    val workers = provider == "cloudflare-workers-ai" || at("api.cloudflare.com")
    val gateway = provider == "cloudflare-ai-gateway" || at("gateway.ai.cloudflare.com")
    val nvidia = provider == "nvidia" || at("integrate.api.nvidia.com")
    val ling = provider == "ant-ling" || at("api.ant-ling.com")
    val deepseek = provider == "deepseek" || at("deepseek.com")
    val grok = provider == "xai" || at("api.x.ai")
    val legacyLimit = at("chutes.ai") || deepseek || moonshot || gateway || together || nvidia || ling || zai
    val noStore = legacyLimit || workers || grok || provider == "cerebras" || at("cerebras.ai") ||
        provider == "opencode" || at("opencode.ai")
    return buildJsonObject {
        put("supportsStore", !noStore)
        put("supportsDeveloperRole", provider == "openai" || host == "api.openai.com")
        put("supportsReasoningEffort", !(grok || zai || moonshot || together || gateway || nvidia || ling))
        put("supportsUsageInStreaming", true)
        put("maxTokensField", if (legacyLimit) "max_tokens" else "max_completion_tokens")
        put("requiresReasoningContentOnAssistantMessages", deepseek)
        put("thinkingFormat", when {
            deepseek || ling -> "deepseek"
            zai -> "zai"
            together -> "together"
            router -> "openrouter"
            else -> "openai"
        })
        if (provider == "openrouter" && id.startsWith("anthropic/")) put("cacheControlFormat", "anthropic")
        put("sendSessionAffinityHeaders", router)
        put("sessionAffinityFormat", if (router) "openrouter" else "openai")
        put("supportsLongCacheRetention", !(together || workers || gateway || nvidia || ling))
        for (source in listOf(fields["compat"] as? JsonObject, overrides)) {
            for ((key, value) in source.orEmpty()) if (value != JsonNull) put(key, value)
        }
    }
}

internal fun JsonObject.chatFlag(key: String) = this[key] == JsonPrimitive(true)

private val numericSampling = setOf(
    "temperature", "top_p", "top_k", "min_p", "typical_p", "top_a", "seed", "frequency_penalty",
    "presence_penalty", "repetition_penalty", "repeat_penalty", "length_penalty", "top_logprobs"
)

// Do not let an extension map supply request controls or host credentials.
internal fun JsonObjectBuilder.chatSampling(values: JsonObject?) {
    for ((key, value) in values.orEmpty()) {
        require(value is JsonPrimitive && !value.isString && when (key) {
            in numericSampling -> value.doubleOrNull?.isFinite() == true
            "logprobs" -> value.booleanOrNull != null
            else -> false
        }) { "Unsupported chat sampling parameter" }
        put(key, value)
    }
}

internal fun JsonObjectBuilder.chatRouting(compat: JsonObject) {
    val routing = compat["openRouterRouting"] as? JsonObject
    if (routing != null) putJsonObject("provider") {
        for ((key, value) in routing) {
            val keys = when (key) {
                "sort" -> listOf("by", "partition")
                "max_price" -> listOf("prompt", "completion", "image", "audio", "request")
                "preferred_min_throughput", "preferred_max_latency" -> listOf("p50", "p75", "p90", "p99")
                "allow_fallbacks", "require_parameters", "data_collection", "zdr", "enforce_distillable_text",
                "only", "order", "ignore", "quantizations" -> emptyList()
                else -> continue
            }
            when (value) {
                is JsonObject -> put(key, JsonObject(value.filter { it.key in keys && it.value is JsonPrimitive }))
                is JsonArray -> if (value.all { it is JsonPrimitive && it.isString }) put(key, value)
                is JsonPrimitive -> put(key, value)
            }
        }
    }
    val gateway = (compat["vercelGatewayRouting"] as? JsonObject).orEmpty().filter { (name, routes) ->
        name in listOf("only", "order") && routes is JsonArray && routes.all { it is JsonPrimitive && it.isString }
    }
    if (gateway.isNotEmpty()) putJsonObject("providerOptions") { put("gateway", JsonObject(gateway)) }
}
