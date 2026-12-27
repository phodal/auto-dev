@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai.catalog

import cc.unitmesh.autodev.ai.Model
import kotlinx.serialization.json.*

private fun decode(value: dynamic): JsonObject = Json.parseToJsonElement(JSON.stringify(value)).jsonObject

private fun JsonObject.export(): dynamic = JSON.parse<dynamic>(toString())

private fun List<Model>.export(): Array<dynamic> = map { it.fields.export() }.toTypedArray()

@JsExport
class JsModelCatalog(modelsByProvider: dynamic) {
    private val catalog = ModelCatalog(decode(modelsByProvider).mapValues { (_, models) ->
        models.jsonArray.map { Model(it.jsonObject) }
    })

    fun getProviders(): Array<String> = catalog.getProviders().toTypedArray()
    fun getModels(provider: String? = null) = catalog.getModels(provider).export()
    fun getAllModels(provider: String? = null) = catalog.getAllModels(provider).export()
    fun getModelsOfType(type: String, provider: String? = null) = catalog.getModelsOfType(type, provider).export()
    fun getModel(provider: String, id: String): dynamic =
        catalog.getModel(provider, id)?.fields?.export() ?: undefined

    fun getModelOfType(type: String, provider: String, id: String): dynamic =
        catalog.getModelOfType(type, provider, id)?.fields?.export() ?: undefined
}

@JsExport fun jsGetModelType(model: dynamic) = getModelType(Model(decode(model)))
@JsExport fun jsIsModelType(model: dynamic, type: String) = isModelType(Model(decode(model)), type)
@JsExport fun jsGetSupportedThinkingLevels(model: dynamic) = getSupportedThinkingLevels(Model(decode(model))).toTypedArray()
@JsExport fun jsSupportsXHigh(model: dynamic) = supportsXHigh(Model(decode(model)))
@JsExport fun jsClampThinkingLevel(model: dynamic, level: String) = clampThinkingLevel(Model(decode(model)), level)

@JsExport
fun jsModelsAreEqual(a: dynamic, b: dynamic): Boolean =
    a != null && b != null && modelsAreEqual(Model(decode(a)), Model(decode(b)))

@JsExport
fun jsCalculateCost(model: dynamic, usage: dynamic): dynamic =
    calculateCost(Model(decode(model)), decode(usage)).export()
