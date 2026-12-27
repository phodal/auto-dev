package cc.unitmesh.autodev.coding.models

val defaultModelPerProvider: Map<String, String> = mapOf(
    "amazon-bedrock" to "us.anthropic.claude-opus-5-5",
    "ant-ling" to "Ling-3.1-flash",
    "anthropic" to "claude-opus-5-5",
    "openai" to "gpt-6.2-sol",
    "azure" to "gpt-6.2-sol",
    "openai-codex" to "gpt-6.2-sol",
    "radius" to "deepseek-v4.1-flash",
    "nvidia" to "nvidia/nemotron-3.5-super-vl-120b-a12b",
    "deepseek" to "deepseek-v4-pro",
    "google" to "gemini-4-argon",
    "google-vertex" to "gemini-4-argon",
    "google-ai-ultra" to "gemini-helium",
    "github-copilot" to "gpt-6.1-sol",
    "openrouter" to "moonshotai/kimi-k2.7-code",
    "vercel-ai-gateway" to "zai/glm-5.3",
    "xai" to "grok-4.7",
    "groq" to "openai/gpt-oss-120b",
    "cerebras" to "gpt-oss-120b",
    "zai" to "glm-5.3",
    "zai-coding-cn" to "glm-5.3",
    "mistral" to "mistral-medium-latest",
    "minimax" to "MiniMax-M3",
    "minimax-cn" to "MiniMax-M3",
    "moonshotai" to "kimi-k2.7-code",
    "moonshotai-cn" to "kimi-k2.7-code",
    "huggingface" to "moonshotai/Kimi-K2.7-Code",
    "fireworks" to "accounts/fireworks/models/kimi-k3",
    "together" to "moonshotai/Kimi-K3",
    "baseten" to "zai-org/GLM-5.3",
    "opencode" to "kimi-k3.1-pro",
    "opencode-go" to "kimi-k3.1-pro",
    "kimi-coding" to "kimi-for-coding",
    "meta" to "muse-spark-1.3",
    "cloudflare-workers-ai" to "@cf/zai-org/glm-5.3",
    "cloudflare-ai-gateway" to "workers-ai/@cf/zai-org/glm-5.3",
    "qwen-token-plan" to "qwen3.8-max",
    "qwen-token-plan-cn" to "qwen3.8-max",
    "qwen-token-plan-individual" to "qwen3.8-max",
    "qwen-token-plan-individual-cn" to "qwen3.8-max",
    "xiaomi" to "mimo-v2.6-pro",
    "xiaomi-token-plan-cn" to "mimo-v2.6-pro",
    "xiaomi-token-plan-ams" to "mimo-v2.6-pro",
    "xiaomi-token-plan-sgp" to "mimo-v2.6-pro",
)

/** Model metadata used for selection, with the original catalog entry carried through unchanged. */
class ResolverModel<T>(
    val key: ModelKey,
    val value: T,
    val name: String? = null,
    val rank: Double = 0.0,
) {
    val id get() = key.id
    val provider get() = key.provider
}

enum class ThinkingSuffix { NONE, STRICT, LENIENT }

data class ModelReferenceRequest(
    val text: String,
    val provider: String? = null,
    val thinkingSuffix: ThinkingSuffix = ThinkingSuffix.NONE,
    val fuzzy: Boolean = false,
)

data class ModelReferenceTarget<T>(
    val provider: String,
    val providerModels: List<ResolverModel<T>>,
    val modelText: String,
    val modelId: String,
    val thinkingLevel: String?,
)

sealed interface ModelReferenceResult<T> {
    data class Match<T>(
        val candidates: List<ResolverModel<T>>,
        val usableCount: Int = 0,
        val thinkingLevel: String? = null,
        val warning: String? = null,
    ) : ModelReferenceResult<T> {
        val model get() = candidates.singleOrNull()
    }

    data class NotFound<T>(val target: ModelReferenceTarget<T>? = null) : ModelReferenceResult<T>
}

private val thinkingLevels = setOf("off", "minimal", "low", "medium", "high", "xhigh", "max")
private val datedVersion = Regex("-[0-9]{8}$")

private fun splitThinking(text: String): Pair<String, String>? {
    val colon = text.lastIndexOf(':')
    if (colon < 0) return null
    val suffix = text.substring(colon + 1)
    return if (suffix in thinkingLevels) text.substring(0, colon) to suffix else null
}

private fun <T> splitProvider(text: String, models: List<ResolverModel<T>>): Pair<String, String>? {
    val lowerText = text.lowercase()
    var best: Pair<String, String>? = null
    for (model in models) {
        val provider = model.provider
        val prefix = provider.trim().lowercase()
        if (prefix.isEmpty() || provider.length <= (best?.first?.length ?: 0)) continue
        val slash = lowerText.indexOf('/', prefix.length)
        if (slash < 0 || lowerText.substring(0, slash).trim() != prefix) continue
        val rest = text.substring(slash + 1).trim()
        if (rest.isNotEmpty()) best = provider to rest
    }
    return best
}

class ModelResolver(private val order: Comparator<String> = naturalOrder()) {
    fun <T> resolveModelReference(
        request: ModelReferenceRequest,
        models: List<ResolverModel<T>>,
        usable: (String) -> Boolean,
    ): ModelReferenceResult<T> {
        val text = request.text.trim()
        if (text.isEmpty()) return ModelReferenceResult.NotFound()
        val provider = request.provider?.takeIf { it.isNotEmpty() }
        val pool = if (provider == null) models else models.filter { it.provider.equals(provider, true) }
        resolveText(text, request, pool, usable)?.let { return it }

        val split = splitProvider(text, pool)
        val anchor = if (provider != null) pool.firstOrNull() else pool.firstOrNull { it.provider == split?.first }
        if (anchor == null) return ModelReferenceResult.NotFound()
        val modelText = split?.second ?: text
        val suffix = if (request.thinkingSuffix == ThinkingSuffix.NONE) null else splitThinking(modelText)
        val providerModels = listOf(anchor) + pool.filter { it.provider == anchor.provider && it !== anchor }
        return ModelReferenceResult.NotFound(
            ModelReferenceTarget(anchor.provider, providerModels, modelText, suffix?.first ?: modelText, suffix?.second)
        )
    }

    fun <T> findExactModelReferenceMatch(text: String, models: List<ResolverModel<T>>): ResolverModel<T>? =
        (resolveModelReference(ModelReferenceRequest(text), models) { true } as? ModelReferenceResult.Match<T>)?.model

    private fun <T> resolveText(
        text: String,
        request: ModelReferenceRequest,
        pool: List<ResolverModel<T>>,
        usable: (String) -> Boolean,
    ): ModelReferenceResult.Match<T>? {
        selectReference(text, pool, request.fuzzy, usable)?.let { return it }
        if (request.fuzzy) selectFuzzy(fuzzyMatches(text, pool), usable)?.let { return it }
        if (request.thinkingSuffix == ThinkingSuffix.NONE) return null
        val thinking = splitThinking(text)
        if (thinking != null) {
            val inner = resolveText(thinking.first, request, pool, usable) ?: return null
            return inner.copy(thinkingLevel = thinking.second.takeIf { inner.warning == null })
        }
        val colon = text.lastIndexOf(':')
        if (request.thinkingSuffix == ThinkingSuffix.STRICT || colon < 0) return null
        val inner = resolveText(text.substring(0, colon), request, pool, usable) ?: return null
        val suffix = text.substring(colon + 1)
        return inner.copy(
            thinkingLevel = null,
            warning = "Invalid thinking level \"$suffix\" in pattern \"$text\". Using default instead.",
        )
    }

    private fun <T> selectReference(
        text: String,
        pool: List<ResolverModel<T>>,
        fuzzy: Boolean,
        usable: (String) -> Boolean,
    ): ModelReferenceResult.Match<T>? {
        val raw = pool.filter { it.id.equals(text, true) }
        val split = splitProvider(text, pool)
        val named = split?.let { (provider, id) ->
            val providerModels = pool.filter { it.provider == provider }
            providerModels.firstOrNull { it.id.equals(id, true) }
                ?: raw.firstOrNull { it.provider == provider }
                ?: if (fuzzy) bestFuzzy(fuzzyMatches(id, providerModels)) else null
        }
        val others = raw.filter { it !== named }
        val candidates = listOfNotNull(named) + others
        if (candidates.isEmpty()) return null
        if (candidates.all { it.provider == candidates.first().provider }) return matched(candidates.first())
        if (named != null && usable(named.provider)) return matched(named)
        val usableOthers = others.filter { usable(it.provider) }
        if (usableOthers.size == 1) return matched(usableOthers.single())
        if (usableOthers.isEmpty() && named != null) return matched(named)
        return ModelReferenceResult.Match(candidates, usableOthers.size)
    }

    private fun <T> matched(model: ResolverModel<T>) = ModelReferenceResult.Match(listOf(model))

    private fun <T> fuzzyMatches(text: String, models: List<ResolverModel<T>>) =
        models.filter { it.id.contains(text, true) || it.name?.contains(text, true) == true }

    private fun <T> bestFuzzy(models: List<ResolverModel<T>>): ResolverModel<T>? {
        val rank = models.minOfOrNull { it.rank } ?: return null
        val ranked = models.filter { it.rank == rank }
        val aliases = ranked.filterNot { datedVersion.containsMatchIn(it.id) }
        return aliases.ifEmpty { ranked }.maxWithOrNull { a, b -> order.compare(a.id, b.id) }
    }

    private fun <T> selectFuzzy(
        matches: List<ResolverModel<T>>,
        usable: (String) -> Boolean,
    ): ModelReferenceResult.Match<T>? {
        val usableMatches = if (matches.map { it.provider }.distinct().size > 1) {
            matches.filter { usable(it.provider) }
        } else emptyList()
        val pool = usableMatches.ifEmpty { matches }
        val best = bestFuzzy(pool) ?: return null
        val tied = pool.filter { it.id == best.id }
        if (tied.all { it.provider == best.provider }) return matched(best)
        return ModelReferenceResult.Match(tied, if (usableMatches.isEmpty()) 0 else tied.size)
    }

    fun <T> resolveModelScopeFromModels(patterns: List<String>, models: List<ResolverModel<T>>): ModelScopeResult<T> {
        val scoped = mutableListOf<ScopedResolverModel<T>>()
        val diagnostics = mutableListOf<ModelScopeDiagnostic>()
        val seen = mutableSetOf<ModelKey>()
        for (pattern in patterns) {
            val glob = pattern.any { it == '*' || it == '?' || it == '[' }
            val suffix = if (glob) splitThinking(pattern) else null
            val text = suffix?.first ?: pattern
            val request = if (glob) ModelReferenceRequest(text)
                else ModelReferenceRequest(text, thinkingSuffix = ThinkingSuffix.LENIENT, fuzzy = true)
            val result = resolveModelReference(request, models) { true }
            val matches = when (result) {
                is ModelReferenceResult.Match -> {
                    result.warning?.let { diagnostics += ModelScopeDiagnostic("invalid-thinking-level", it, pattern) }
                    if (result.model == null) {
                        val providers = result.candidates.map { it.provider }.distinct().sortedWith(order).joinToString(", ")
                        diagnostics += ModelScopeDiagnostic(
                            "ambiguous", "Pattern \"$pattern\" matches several providers: $providers. Use provider/id to choose one.",
                            pattern,
                        )
                    }
                    result.candidates
                }
                is ModelReferenceResult.NotFound -> if (glob) {
                    val matcher = ModelGlob(text)
                    models.filter { matcher.matches("${it.provider}/${it.id}") || matcher.matches(it.id) }
                } else emptyList()
            }
            if (matches.isEmpty()) {
                diagnostics += ModelScopeDiagnostic("no-match", "No models match pattern \"$pattern\"", pattern)
            }
            val thinking = if (glob) suffix?.second else (result as? ModelReferenceResult.Match<T>)?.thinkingLevel
            for (model in matches) {
                if (seen.add(model.key)) scoped += ScopedResolverModel(model, thinking)
            }
        }
        return ModelScopeResult(scoped, diagnostics)
    }

    fun <T> resolveCliModel(
        cliProvider: String?,
        cliModel: String?,
        cliThinking: String?,
        inlineApiKey: Boolean,
        models: List<ResolverModel<T>>,
        usable: (String) -> Boolean,
    ): CliModelResult<T> {
        if (cliModel.isNullOrEmpty()) return CliModelResult()
        if (models.isEmpty()) return CliModelResult(error = "No models available. Check your installation or add models to models.json.")
        if (!cliProvider.isNullOrEmpty() && models.none { it.provider.equals(cliProvider, true) }) {
            return CliModelResult(error = "Unknown provider \"$cliProvider\". Use --list-models to see available providers/models.")
        }
        val request = ModelReferenceRequest(cliModel, cliProvider, ThinkingSuffix.STRICT, fuzzy = true)
        return when (val result = resolveModelReference(request, models) { !inlineApiKey && usable(it) }) {
            is ModelReferenceResult.Match -> {
                val model = result.model
                if (model != null) return CliModelResult(model, result.thinkingLevel, result.warning)
                val matches = result.candidates.map { "${it.provider}/${it.id}" }.sortedWith(order).joinToString(", ")
                val hint = when {
                    inlineApiKey -> "--api-key does not choose a provider."
                    result.usableCount == 0 -> "No matching provider is authenticated."
                    else -> "More than one matching provider is authenticated."
                }
                CliModelResult(error = "Model \"$cliModel\" is ambiguous across providers: $matches. $hint Use --provider or provider/model.")
            }
            is ModelReferenceResult.NotFound -> {
                val target = result.target ?: return CliModelResult(
                    error = "Model \"$cliModel\" not found. Use --list-models to see available models.",
                )
                val thinking = cliThinking?.takeIf { it.isNotEmpty() }
                val id = if (thinking == null) target.modelId else target.modelText
                val suffix = target.thinkingLevel.takeIf { thinking == null }
                val base = target.providerModels.firstOrNull { it.id == defaultModelPerProvider[target.provider] }
                    ?: target.providerModels.first()
                CliModelResult(
                    base, suffix,
                    "Model \"$id\" not found for provider \"${target.provider}\". Using custom model id.",
                    customId = id,
                    enableReasoning = (thinking ?: suffix)?.let { it != "off" } == true,
                )
            }
        }
    }
}

data class ScopedResolverModel<T>(val model: ResolverModel<T>, val thinkingLevel: String? = null)
data class ModelScopeDiagnostic(val code: String, val message: String, val pattern: String)
data class ModelScopeResult<T>(
    val scopedModels: List<ScopedResolverModel<T>>,
    val diagnostics: List<ModelScopeDiagnostic>,
)
data class CliModelResult<T>(
    val model: ResolverModel<T>? = null,
    val thinkingLevel: String? = null,
    val warning: String? = null,
    val error: String? = null,
    val customId: String? = null,
    val enableReasoning: Boolean = false,
)
