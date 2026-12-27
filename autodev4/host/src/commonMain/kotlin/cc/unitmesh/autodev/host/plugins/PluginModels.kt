package cc.unitmesh.autodev.host.plugins

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.coding.models.ModelKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Host-owned physical chat target. Plugins never receive this object. */
class HostModelTarget(
    model: Model,
    val stream: ModelStream,
    options: JsonObject = JsonObject(emptyMap()),
) {
    // JsonObject can wrap mutable maps, including a host's nested headers.
    val model = Model(Json.parseToJsonElement(model.fields.toString()).jsonObject)
    val options = Json.parseToJsonElement(options.toString()).jsonObject
}

/** Plugin choice: a host-approved physical key and an optional thinking level. */
data class PluginRouteChoice(val model: ModelKey, val thinkingLevel: String? = null)

/** Per-request routing input. JSON omits messages, options, endpoints, headers and credentials. */
class PluginRouteCall(
    val model: ModelKey,
    val thinkingLevel: String,
    val previous: ModelKey?,
    targets: List<ModelKey>,
    val signal: AbortSignal,
) {
    val targets = targets.toList()

    fun toJson(): JsonObject = buildJsonObject {
        putJsonObject("model") {
            put("provider", model.provider)
            put("id", model.id)
        }
        put("thinkingLevel", thinkingLevel)
        previous?.let { key ->
            putJsonObject("previous") {
                putJsonObject("model") {
                    put("provider", key.provider)
                    put("id", key.id)
                }
            }
        }
        putJsonArray("targets") {
            for (target in targets) {
                add(buildJsonObject {
                    put("provider", target.provider)
                    put("id", target.id)
                })
            }
        }
    }
}

internal fun parsePluginRouteChoice(value: JsonObject): PluginRouteChoice {
    require(value.keys.all { it == "model" || it == "thinkingLevel" }) { "Invalid route choice" }
    val model = value["model"] as? JsonObject ?: throw IllegalArgumentException("Invalid route choice")
    require(model.keys.all { it == "provider" || it == "id" }) { "Invalid route choice" }
    val thinking = value["thinkingLevel"]
    val thinkingLevel = when (thinking) {
        null -> null
        is JsonPrimitive -> {
            require(thinking.isString && thinking.content.isNotBlank()) { "Invalid route choice" }
            thinking.content
        }
        else -> throw IllegalArgumentException("Invalid route choice")
    }
    return PluginRouteChoice(
        ModelKey(model.requiredRouteText("provider"), model.requiredRouteText("id")),
        thinkingLevel,
    )
}

private fun JsonObject.requiredRouteText(key: String): String {
    val text = string(key)
    require(!text.isNullOrBlank()) { "Invalid route choice" }
    val value = this[key] as? JsonPrimitive
    require(value != null && value.isString) { "Invalid route choice" }
    return text
}
