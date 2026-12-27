package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.provider.ModelStreams
import cc.unitmesh.autodev.coding.VirtualModelSpec
import cc.unitmesh.autodev.coding.createVirtualModel
import cc.unitmesh.autodev.coding.isVirtualModel
import cc.unitmesh.autodev.coding.models.ModelKey
import cc.unitmesh.autodev.host.plugins.HostModelTarget
import cc.unitmesh.autodev.host.plugins.PluginGrant
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

private val thinkingLevels = setOf("off", "minimal", "low", "medium", "high", "xhigh", "max")
private val routingKeys = setOf("provider", "id", "targets", "thinkingLevel")
private val virtualModelKeys = setOf("provider", "id")

internal class PluginRouting(
    val provider: String,
    val id: String,
    val targets: List<String>,
    val thinkingLevel: String,
)

internal class BoundPluginRouting(
    val model: Model,
    val targets: List<HostModelTarget>,
    val thinkingLevel: String,
)

internal class PluginGrantMismatch : IllegalArgumentException()

internal fun parseVirtualModels(spec: JsonObject): Set<ModelKey> {
    val listed = spec["virtualModels"] ?: return emptySet()
    val keys = listed.jsonArray.map { entry ->
        val item = entry.jsonObject
        require(item.keys == virtualModelKeys)
        ModelKey(item.requiredId("provider"), item.requiredId("id"))
    }
    require(keys.distinct().size == keys.size)
    return keys.toSet()
}

internal fun parsePluginRouting(document: JsonObject): PluginRouting? {
    val value = document["routing"] ?: return null
    val spec = value.jsonObject
    require(spec.keys.all { it in routingKeys })
    require("provider" in spec && "id" in spec && "targets" in spec)
    val targets = spec.getValue("targets").jsonArray.map { it.requiredId() }
    require(targets.isNotEmpty())
    require(targets.distinct().size == targets.size)
    val thinking = spec["thinkingLevel"]?.requiredId() ?: "off"
    require(thinking in thinkingLevels)
    return PluginRouting(spec.requiredId("provider"), spec.requiredId("id"), targets, thinking)
}

internal fun requireRoutingGrant(routing: PluginRouting, grants: List<PluginGrant>) {
    val key = ModelKey(routing.provider, routing.id)
    if (grants.none { key in it.virtualModels }) throw PluginGrantMismatch()
}

/** Inherit the caller-verified physical model. The manifest lists ids only. */
internal fun bindPluginRouting(routing: PluginRouting, caller: Model, options: JsonObject): BoundPluginRouting {
    require(!isVirtualModel(caller))
    require(caller.provider.isNotBlank() && caller.id.isNotBlank() && caller.api.isNotBlank())
    // Route with the requested level. ExecutionHost clamps it to the chosen physical model.
    val thinkingLevel = routing.thinkingLevel
    val levels = if (thinkingLevel == "off") listOf("off") else listOf("off", thinkingLevel)
    val virtual = createVirtualModel(
        VirtualModelSpec(routing.provider, routing.id, routing.id, thinkingLevels = levels)
    )
    val streams = ModelStreams.builtIn()
    val targets = routing.targets.map { id ->
        require(caller.provider != routing.provider || id != routing.id)
        val physical = inheritPhysical(caller, id)
        HostModelTarget(physical, streams.boundTo(physical), options)
    }
    return BoundPluginRouting(virtual, targets, thinkingLevel)
}

private fun inheritPhysical(caller: Model, id: String): Model {
    val fields = caller.fields.toMutableMap()
    fields["id"] = JsonPrimitive(id)
    return Model(JsonObject(fields))
}

private fun JsonObject.requiredId(key: String): String = getValue(key).requiredId()

private fun JsonElement.requiredId(): String {
    val value = this as? JsonPrimitive ?: throw IllegalArgumentException()
    require(value.isString)
    val text = value.content
    require(text.isNotBlank() && text == text.trim() && text.none { it.isISOControl() })
    return text
}
