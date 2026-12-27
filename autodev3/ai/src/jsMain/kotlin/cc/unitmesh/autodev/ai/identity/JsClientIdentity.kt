@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai.identity

import kotlinx.serialization.json.*
import kotlin.js.json

private fun decode(value: dynamic): JsonObject? {
    if (value == null) return null
    val fields = jsMergeClientIdentity(arrayOf(value))
    return Json.parseToJsonElement(JSON.stringify(fields)).jsonObject
}

private fun target(value: dynamic): ClientIdentityTarget {
    val url: String = value.baseUrl
    val host = try {
        js("new URL(url).hostname") as String
    } catch (_: Throwable) {
        null
    }
    return ClientIdentityTarget(value.provider, url, host)
}

private fun Map<String, String>.export(): dynamic {
    val headers = json()
    for ((name, value) in this) headers[name] = value
    return headers
}

private fun runtimeDescription(): String {
    val process = js("globalThis.process")
    val versions = process?.versions
    val bun = versions?.bun as? String
    val node = versions?.node as? String
    val runtime = when {
        !bun.isNullOrEmpty() -> "bun/$bun"
        !node.isNullOrEmpty() -> "node/${process.version}"
        else -> return "browser"
    }
    return "${process.platform}; $runtime; ${process.arch}"
}

@JsExport
fun jsIdentityBindings(version: String?): dynamic {
    val pi = version?.let { PiUserAgent(it, runtimeDescription()) }
    val bindings = json().asDynamic()
    bindings.PI_ATTRIBUTION = JSON.parse<dynamic>(PI_ATTRIBUTION.toString())
    bindings.getClientVersion = { value: dynamic -> getClientVersion(decode(value), pi) }
    bindings.formatUserAgent = { value: dynamic -> formatUserAgent(decode(value), pi) }
    bindings.getIdentityHeaders = { model: dynamic, value: dynamic ->
        getIdentityHeaders(target(model), decode(value), pi).export()
    }
    bindings.getAttributionHeaders = { model: dynamic, value: dynamic ->
        getAttributionHeaders(target(model), decode(value)).export()
    }
    bindings.getOpenCodeSessionHeaders = { model: dynamic, sessionId: String? ->
        getOpenCodeSessionHeaders(target(model), sessionId)?.export() ?: undefined
    }
    return bindings
}

@JsExport
fun jsMergeClientIdentity(sources: Array<dynamic>): dynamic =
    mergeIdentityFields(sources, json()) { source, field ->
        val value = source[field]
        if (value !== undefined) this[field] = value
    } ?: undefined

private val delegated = listOf(
    "getProviders", "getProvider", "getModels", "getModel", "getModelsOfType", "getModelOfType", "getAllModels",
    "refresh", "checkAuth", "getAvailable", "getAvailableOfType", "getAllAvailable", "getAuth", "login", "logout",
)
private val mutable = listOf("setProvider", "deleteProvider", "clearProviders")
private val requests = listOf(
    "stream", "complete", "streamSimple", "completeSimple", "streamDeferred", "fetchDeferred", "cancelDeferred",
    "generateImages", "classify",
)

/** Only request options are copied. Keep the registry, model objects and callbacks owned by the host. */
@JsExport
fun jsWithClientIdentity(models: dynamic, identity: dynamic): dynamic {
    val wrapped = json().asDynamic()
    for (key in delegated) {
        if (jsTypeOf(models[key]) == "function") wrapped[key] = models[key].bind(models)
    }
    if (mutable.all { jsTypeOf(models[it]) == "function" }) {
        for (key in mutable) wrapped[key] = models[key].bind(models)
    }
    for (key in requests) {
        wrapped[key] = { model: dynamic, input: dynamic, options: dynamic ->
            val copy = js("Object").assign(json(), options)
            copy.identity = jsMergeClientIdentity(arrayOf(identity, options?.identity))
            models[key](model, input, copy)
        }
    }
    return wrapped
}
