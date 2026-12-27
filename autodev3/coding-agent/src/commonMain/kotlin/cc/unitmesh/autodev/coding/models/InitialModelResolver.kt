package cc.unitmesh.autodev.coding.models

interface InitialModelCatalog<T> {
    fun hasConfiguredAuth(provider: String): Boolean
    fun getModel(provider: String, id: String): ResolverModel<T>?
    fun availableSnapshot(): List<ResolverModel<T>>
    fun recommendedModelId(provider: String): String?
    fun refreshableProviders(): Map<String, String> = emptyMap()
    suspend fun refresh(provider: String): CatalogRefresh = CatalogRefresh.SKIPPED
}

enum class CatalogRefresh { SKIPPED, SUCCESS, FAILED, TIMED_OUT }

data class InitialModelOptions<T>(
    val scopedModels: List<ScopedResolverModel<T>> = emptyList(),
    val isContinuing: Boolean = false,
    val sessionModel: ModelKey? = null,
    val defaultProvider: String? = null,
    val defaultModelId: String? = null,
    val defaultThinkingLevel: String? = null,
    val modelThinkingLevel: (String) -> String? = { null },
)

data class InitialModelResult<T>(
    val model: ResolverModel<T>?,
    val thinkingLevel: String,
    val fallbackMessage: String? = null,
)

fun <T> findProviderDefault(
    recommendedModelId: () -> String?,
    provider: String,
    models: List<ResolverModel<T>>,
): ResolverModel<T>? {
    val recommended = runCatching(recommendedModelId).getOrNull()
    return models.firstOrNull { it.id == recommended }
        ?: models.firstOrNull { it.id == defaultModelPerProvider[provider] }
}

suspend fun <T> findInitialModel(
    options: InitialModelOptions<T>,
    catalog: InitialModelCatalog<T>,
): InitialModelResult<T> {
    fun thinking(model: ResolverModel<T>?, scopedLevel: String? = null): String =
        scopedLevel ?: model?.let { options.modelThinkingLevel("${it.provider}/${it.id}") }
        ?: options.defaultThinkingLevel ?: "medium"

    val scoped = options.scopedModels.firstOrNull()
    if (!options.isContinuing && scoped != null) {
        return InitialModelResult(scoped.model, thinking(scoped.model, scoped.thinkingLevel))
    }

    val pending = catalog.refreshableProviders().toMutableMap()
    val warnings = mutableListOf<String>()
    var timedOut = false
    suspend fun discover(provider: String) {
        val name = pending.remove(provider) ?: return
        if (timedOut) return
        when (catalog.refresh(provider)) {
            CatalogRefresh.TIMED_OUT -> {
                timedOut = true
                warnings += "The $name model catalog refresh timed out."
            }
            CatalogRefresh.FAILED -> warnings += "Could not refresh the $name model catalog."
            else -> Unit
        }
    }

    suspend fun restore(provider: String, id: String): ResolverModel<T>? {
        if (!catalog.hasConfiguredAuth(provider)) return null
        val cached = catalog.getModel(provider, id)
        if (cached != null || provider !in pending) return cached
        discover(provider)
        return catalog.availableSnapshot().firstOrNull { it.provider == provider && it.id == id }
    }

    var model = options.sessionModel?.let { previous ->
        restore(previous.provider, previous.id).also {
            if (it == null) warnings += "Could not restore model ${previous.provider}/${previous.id}."
        }
    }
    if (model == null && !options.defaultProvider.isNullOrEmpty() && !options.defaultModelId.isNullOrEmpty()) {
        model = restore(options.defaultProvider, options.defaultModelId)
    }
    if (model == null) {
        val byProvider = catalog.availableSnapshot().groupBy { it.provider }
        val providers = defaultModelPerProvider.keys + byProvider.keys + pending.keys
        for (provider in providers) {
            val models = if (provider in pending) {
                discover(provider)
                catalog.availableSnapshot().filter { it.provider == provider }
            } else byProvider[provider].orEmpty()
            if (models.isEmpty()) continue
            model = findProviderDefault({ catalog.recommendedModelId(provider) }, provider, models)
            if (model != null) break
        }
        if (model == null) model = catalog.availableSnapshot().firstOrNull()
    }
    return InitialModelResult(model, thinking(model), warnings.joinToString(" ").ifEmpty { null })
}
