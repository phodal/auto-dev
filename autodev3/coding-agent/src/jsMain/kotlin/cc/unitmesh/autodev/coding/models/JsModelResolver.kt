@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.models

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import kotlin.js.Promise
import kotlin.js.json

private val resolver = ModelResolver(Comparator { a, b -> a.asDynamic().localeCompare(b) as Int })

private fun wrap(model: dynamic): ResolverModel<Any> = ResolverModel(
    ModelKey(model.provider as String, model.id as String, model.type as? String ?: "chat"),
    model.unsafeCast<Any>(),
    model.name as? String,
    (model.rank as? Number)?.toDouble() ?: 0.0,
)

private fun wrapModels(models: dynamic): List<ResolverModel<Any>> {
    val seen = js("new Map()")
    return models.unsafeCast<Array<dynamic>>().map { model ->
        val existing = seen.get(model)
        if (existing != null) existing.unsafeCast<ResolverModel<Any>>()
        else wrap(model).also { seen.set(model, it) }
    }
}

private fun ResolverModel<Any>?.export(): dynamic = if (this == null) undefined else value

@JsExport
val jsDefaultModelPerProvider: dynamic = json().also { result ->
    for ((provider, id) in defaultModelPerProvider) result[provider] = id
}

@JsExport
fun jsResolveModelReference(request: dynamic, models: dynamic, usable: dynamic): dynamic {
    val suffix = when (request.thinkingSuffix as? String) {
        "strict" -> ThinkingSuffix.STRICT
        "lenient" -> ThinkingSuffix.LENIENT
        else -> ThinkingSuffix.NONE
    }
    val query = ModelReferenceRequest(
        request.text as String, request.provider as? String, suffix, request.fuzzy == true,
    )
    return when (val result = resolver.resolveModelReference(query, wrapModels(models)) { usable(it) == true }) {
        is ModelReferenceResult.Match -> {
            val output = if (result.model != null) json("status" to "resolved", "model" to result.model.export())
            else json(
                "status" to "ambiguous",
                "candidates" to result.candidates.map { it.value }.toTypedArray(),
                "usableCount" to result.usableCount,
            )
            if (result.thinkingLevel != null || result.warning != null) {
                output["thinkingLevel"] = result.thinkingLevel ?: undefined
            }
            if (result.warning != null) output["warning"] = result.warning
            output
        }
        is ModelReferenceResult.NotFound -> json("status" to "not-found").also { output ->
            result.target?.let { target ->
                output["target"] = json(
                    "provider" to target.provider,
                    "providerModels" to target.providerModels.map { it.value }.toTypedArray(),
                    "modelText" to target.modelText,
                    "modelId" to target.modelId,
                    "thinkingLevel" to (target.thinkingLevel ?: undefined),
                )
            }
        }
    }
}

@JsExport
fun jsFindExactModelReferenceMatch(text: String, models: dynamic): dynamic =
    resolver.findExactModelReferenceMatch(text, wrapModels(models)).export()

@JsExport
fun jsResolveModelScopeFromModels(patterns: Array<String>, models: dynamic): dynamic {
    val result = resolver.resolveModelScopeFromModels(patterns.toList(), wrapModels(models))
    return json(
        "scopedModels" to result.scopedModels.map {
            json("model" to it.model.value, "thinkingLevel" to (it.thinkingLevel ?: undefined))
        }.toTypedArray(),
        "diagnostics" to result.diagnostics.map {
            json("type" to "warning", "code" to it.code, "message" to it.message, "pattern" to it.pattern)
        }.toTypedArray(),
    )
}

@JsExport
fun jsResolveModelScopeWithDiagnostics(
    patterns: Array<String>,
    runtime: dynamic,
    options: dynamic = undefined,
): Promise<dynamic> = startPromise {
    jsResolveModelScopeFromModels(patterns, resolve(runtime.getAvailable(undefined, options)))
}

@JsExport
fun jsResolveCliModel(options: dynamic): dynamic {
    val runtime = options.modelRuntime
    val text = options.cliModel as? String
    val models = if (text.isNullOrEmpty()) emptyList() else wrapModels(runtime.getModels())
    val result = resolver.resolveCliModel(
        options.cliProvider as? String, text, options.cliThinking as? String, options.inlineApiKey == true,
        models,
    ) { runtime.hasConfiguredAuth(it) == true }
    var model = result.model.export()
    val id = result.customId
    if (id != null) {
        model = js("Object.assign")(json(), model, json("id" to id, "name" to id))
        if (result.enableReasoning) model.reasoning = true
    }
    return json("model" to model, "warning" to (result.warning ?: undefined), "error" to (result.error ?: undefined)).also {
        if (result.model != null) it["thinkingLevel"] = result.thinkingLevel ?: undefined
    }
}

private fun recommendation(runtime: dynamic, provider: String): String? = try {
    val entry = runtime.getProvider?.call(runtime, provider)
    entry?.getDefaultModelId?.call(entry) as? String
} catch (_: dynamic) {
    null
}

@JsExport
fun jsFindProviderDefault(runtime: dynamic, provider: String, models: dynamic): dynamic =
    findProviderDefault({ recommendation(runtime, provider) }, provider, wrapModels(models)).export()

private class JsInitialModelCatalog(private val runtime: dynamic) : InitialModelCatalog<Any> {
    private var signal: dynamic = null

    override fun hasConfiguredAuth(provider: String): Boolean = runtime.hasConfiguredAuth(provider) == true

    override fun getModel(provider: String, id: String): ResolverModel<Any>? {
        val model = runtime.getModel(provider, id)
        return if (model == null) null else wrap(model)
    }

    override fun availableSnapshot(): List<ResolverModel<Any>> = wrapModels(runtime.getAvailableSnapshot())

    override fun recommendedModelId(provider: String): String? = recommendation(runtime, provider)

    override fun refreshableProviders(): Map<String, String> {
        val offline = js("typeof process !== 'undefined' && process.env && process.env.PI_OFFLINE !== undefined") == true
        if (offline || runtime.getProviders == null || runtime.refresh == null) return emptyMap()
        val providers = runtime.getProviders().unsafeCast<Array<dynamic>>()
        return buildMap {
            for (provider in providers) {
                val id = provider.id as String
                if (provider.getDefaultModelId != null && provider.refreshModels != null && hasConfiguredAuth(id)) {
                    put(id, provider.name as String)
                }
            }
        }
    }

    override suspend fun refresh(provider: String): CatalogRefresh {
        if (signal?.aborted == true) return CatalogRefresh.SKIPPED
        if (signal == null) {
            val timeout = js("typeof AbortSignal !== 'undefined' && typeof AbortSignal.timeout === 'function'")
            if (timeout != true) return CatalogRefresh.SKIPPED
            signal = js("AbortSignal.timeout(5000)")
        }
        val result = resolve(runtime.refresh(json("providers" to arrayOf(provider), "signal" to signal)))
        return when {
            result.aborted == true -> CatalogRefresh.TIMED_OUT
            result.errors.has(provider) == true -> CatalogRefresh.FAILED
            else -> CatalogRefresh.SUCCESS
        }
    }
}

@JsExport
fun jsFindInitialModel(options: dynamic): Promise<dynamic> =
    startPromise {
        val scoped = options.scopedModels.unsafeCast<Array<dynamic>>().map {
            ScopedResolverModel(wrap(it.model), it.thinkingLevel as? String)
        }
        val session = options.sessionModel
        val previous = if (session == null) null else ModelKey(session.provider as String, session.modelId as String)
        val levels = options.modelThinkingLevels
        val result = findInitialModel(
            InitialModelOptions(
                scoped, options.isContinuing == true, previous, options.defaultProvider as? String,
                options.defaultModelId as? String, options.defaultThinkingLevel as? String,
            ) { key -> if (levels == null) null else levels[key] as? String },
            JsInitialModelCatalog(options.modelRuntime),
        )
        json(
            "model" to result.model.export(), "thinkingLevel" to result.thinkingLevel,
            "fallbackMessage" to (result.fallbackMessage ?: undefined),
        )
    }
