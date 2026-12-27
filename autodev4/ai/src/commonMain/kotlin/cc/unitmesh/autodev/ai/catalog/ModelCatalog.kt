package cc.unitmesh.autodev.ai.catalog

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.estimate.availableThinkingLevels
import cc.unitmesh.autodev.ai.estimate.effectiveLevel
import cc.unitmesh.autodev.ai.string

/** Static provider catalogs supplied by the host in listing order. */
class ModelCatalog(modelsByProvider: Map<String, List<Model>>) {
    private val providers = modelsByProvider.mapValues { (_, models) -> models.toList() }

    fun getProviders(): List<String> = providers.keys.toList()

    fun getAllModels(provider: String? = null): List<Model> =
        if (provider == null) providers.values.flatten() else providers[provider].orEmpty().toList()

    fun getModelsOfType(type: String, provider: String? = null): List<Model> =
        getAllModels(provider).filter { getModelType(it) == type }

    fun getModelOfType(type: String, provider: String, id: String): Model? =
        providers[provider]?.firstOrNull { it.id == id && getModelType(it) == type }

    fun getModels(provider: String? = null): List<Model> = getModelsOfType("chat", provider)

    fun getModel(provider: String, id: String): Model? = getModelOfType("chat", provider, id)
}

fun getModelType(model: Model): String = model.fields.string("type") ?: "chat"

fun isModelType(model: Model, type: String): Boolean = getModelType(model) == type

fun modelsAreEqual(a: Model?, b: Model?): Boolean =
    a != null && b != null && getModelType(a) == getModelType(b) &&
        a.fields.string("id") == b.fields.string("id") &&
        a.fields.string("provider") == b.fields.string("provider")

fun getSupportedThinkingLevels(model: Model): List<String> = availableThinkingLevels(model)

fun supportsXHigh(model: Model): Boolean = "xhigh" in getSupportedThinkingLevels(model)

fun clampThinkingLevel(model: Model, level: String): String = effectiveLevel(model, level)
