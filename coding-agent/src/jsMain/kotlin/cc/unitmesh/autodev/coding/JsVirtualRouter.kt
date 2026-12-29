package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.asObject
import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.catalog.clampThinkingLevel
import kotlin.js.json

/** Registered virtual catalog entry and the original definition that owns `route`. */
private class RegisteredVirtual(val model: dynamic, val definition: dynamic)

/**
 * JS-only table of virtual models. Lookup of physical and virtual catalog entries is
 * supplied by [getModel]; streaming stays with the runtime.
 */
internal class JsVirtualRouter(private val getModel: (String, String) -> dynamic) {
    private val models = linkedMapOf<String, LinkedHashMap<String, RegisteredVirtual>>()

    fun register(definition: dynamic) {
        val providerId = definition?.provider as? String
        val id = definition?.id as? String
        require(!providerId.isNullOrBlank() && !id.isNullOrBlank()) {
            "Virtual model provider and id must not be empty."
        }
        val provider = providerId
        val modelId = id
        require(jsTypeOf(definition.route) == "function") { "Virtual model $provider/$modelId needs a route function." }
        val existing = catalog(provider, modelId)
        require(existing == null || jsIsVirtualModel(existing)) {
            "Virtual model $provider/$modelId conflicts with a physical model."
        }
        val bucket = models.getOrPut(provider) { linkedMapOf() }
        bucket[modelId] = RegisteredVirtual(jsCreateVirtualModel(definition), definition)
    }

    fun unregister(provider: String, id: String) {
        val bucket = models[provider] ?: return
        if (bucket.remove(id) == null) return
        if (bucket.isEmpty()) models.remove(provider)
    }

    fun get(provider: String, id: String): dynamic = models[provider]?.get(id)?.model ?: undefined

    fun list(provider: String?): Array<dynamic> {
        val entries = if (provider == null) models.values.flatMap { it.values }
        else models[provider]?.values ?: emptyList()
        return entries.map { it.model }.toTypedArray()
    }

    suspend fun resolve(model: dynamic, messages: dynamic, options: dynamic): dynamic {
        val providerId = model?.provider as? String ?: ""
        val id = model?.id as? String ?: ""
        val name = "Virtual model $providerId/$id"
        val virtual = models[providerId]?.get(id) ?: error("$name is not registered.")
        val transcript = messages ?: js("[]")
        val latest = jsFindLatestResponse(transcript)
        val previousModel = physical(latest?.provider as? String, latest?.model as? String)
        val failed = options?.failed
        val failedModel = physical(failed?.provider as? String, failed?.model as? String)
        val request = js("Object").assign(json(), options ?: json())
        request.model = model
        request.messages = transcript
        if (previousModel != null) {
            request.previous = json(
                "model" to previousModel,
                "thinkingLevel" to (latest.thinkingLevel ?: undefined),
            )
        } else js("delete request.previous")
        if (failedModel != null) {
            request.failed = json(
                "model" to failedModel,
                "thinkingLevel" to (failed.thinkingLevel ?: undefined),
                "message" to failed,
            )
        } else js("delete request.failed")
        val route = resolve(virtual.definition.route.call(virtual.definition, request))
        val targetProvider = route?.model?.provider as? String
        val targetId = route?.model?.id as? String
        val routed = "$name routed to ${targetProvider ?: ""}/${targetId ?: ""}"
        // Use the catalog object so a router cannot inject keys, headers, or endpoints.
        val target = physical(targetProvider, targetId)
        require(target != null) { "$routed, which is not a physical model." }
        val requested = route.thinkingLevel as? String ?: ""
        return json(
            "model" to target,
            "thinkingLevel" to clampThinkingLevel(Model(asObject(target)), requested),
            "state" to (if (route.state !== undefined) route.state else undefined),
        )
    }

    private fun catalog(provider: String, id: String): dynamic {
        val found = getModel(provider, id)
        return if (found == null) null else found
    }

    private fun physical(provider: String?, id: String?): dynamic {
        if (provider.isNullOrBlank() || id.isNullOrBlank()) return null
        val found = catalog(provider, id) ?: return null
        return if (jsIsVirtualModel(found)) null else found
    }
}
