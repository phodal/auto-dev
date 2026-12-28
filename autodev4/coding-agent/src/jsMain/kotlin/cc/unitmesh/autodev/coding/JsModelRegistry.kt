@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import kotlin.js.Promise
import kotlin.js.json

private fun missing(value: dynamic): Boolean = value == null || jsTypeOf(value) == "undefined"

private fun errorText(error: dynamic): String {
    val cause = error?.cause
    val causeMessage = cause?.message as? String
    if (!causeMessage.isNullOrEmpty() && cause is Error) return causeMessage
    val message = error?.message as? String
    if (!message.isNullOrEmpty()) return message
    return js("String")(error) as String
}

/** Request keys bypass the cache. Only an explicitly supplied host owns cached values. */
@JsExport
fun jsClearApiKeyCache(configValues: JsConfigValues? = null) {
    configValues?.clearConfigValueCache()
}

/**
 * Public compatibility facade over a model runtime.
 * Catalog, credential routing, registration and virtual models stay on the runtime.
 */
@JsExport
class JsModelRegistry(private val runtime: JsModelRuntime) {
    fun refresh(options: dynamic = undefined): dynamic = runtime.refresh(options)

    fun getError(): dynamic = runtime.getError()

    fun getAll(): Array<dynamic> = runtime.getModels()

    fun getAvailable(): Array<dynamic> = runtime.getAvailableSnapshot()

    fun find(provider: String, modelId: String): dynamic = runtime.getModel(provider, modelId)

    fun findOfType(type: String, provider: String, modelId: String): dynamic =
        runtime.getModelOfType(type, provider, modelId)

    fun hasConfiguredAuth(model: dynamic): Boolean =
        runtime.hasConfiguredAuth(model?.provider)

    fun getApiKeyAndHeaders(model: dynamic): Promise<dynamic> = startPromise {
        try {
            val resolution = resolve(runtime.getAuth(model))
            if (missing(resolution)) {
                val compatibility = runtime.getCompatibilityRequestConfig(model)
                if (compatibility?.authHeader == true) {
                    return@startPromise json(
                        "ok" to false,
                        "error" to ("No API key found for \"" + model?.provider + "\""),
                    )
                }
                val fallback: dynamic = json("ok" to true)
                if (!missing(compatibility?.headers)) fallback.headers = compatibility.headers
                return@startPromise fallback
            }
            val auth = resolution.auth
            val result: dynamic = json("ok" to true, "apiKey" to auth?.apiKey, "headers" to auth?.headers)
            val baseUrl = auth?.baseUrl
            if (!missing(baseUrl) && baseUrl != "") result.baseUrl = baseUrl
            result.env = resolution.env
            result
        } catch (error: Throwable) {
            authFailure(model, error)
        } catch (error: dynamic) {
            authFailure(model, error)
        }
    }

    fun getProviderAuthStatus(provider: String): dynamic =
        runtime.getProviderAuthStatus(provider)

    fun getProvider(provider: String): dynamic = runtime.getProvider(provider)

    fun stream(model: dynamic, context: dynamic, options: dynamic = undefined): dynamic =
        runtime.stream(model, context, options)

    fun streamSimple(model: dynamic, context: dynamic, options: dynamic = undefined): dynamic =
        runtime.streamSimple(model, context, options)

    fun complete(model: dynamic, context: dynamic, options: dynamic = undefined): Promise<dynamic> =
        runtime.complete(model, context, options)

    fun getModelsOfType(type: String, provider: dynamic = undefined): Array<dynamic> =
        runtime.getModelsOfType(type, provider)

    fun getAvailableOfType(type: String, provider: dynamic = undefined, options: dynamic = undefined): Promise<dynamic> =
        runtime.getAvailableOfType(type, provider, options)

    fun getModelOfType(type: String, provider: String, modelId: String): dynamic =
        runtime.getModelOfType(type, provider, modelId)

    fun classify(model: dynamic, context: dynamic, options: dynamic = undefined): Promise<dynamic> =
        runtime.classify(model, context, options)

    fun generateImages(model: dynamic, context: dynamic, options: dynamic = undefined): Promise<dynamic> =
        runtime.generateImages(model, context, options)

    fun getProviderDisplayName(provider: String): String {
        val found = runtime.getProvider(provider)
        val name = found?.name as? String
        return if (name.isNullOrEmpty()) provider else name
    }

    fun getProviderAuth(provider: String): Promise<dynamic> =
        runtime.getAuth(provider)

    fun getApiKeyForProvider(provider: String): Promise<dynamic> = startPromise {
        try {
            val resolution = resolve(runtime.getAuth(provider))
            if (missing(resolution)) undefined else resolution.auth?.apiKey ?: undefined
        } catch (_: Throwable) {
            undefined
        } catch (_: dynamic) {
            undefined
        }
    }

    fun isUsingOAuth(model: dynamic): Boolean =
        runtime.isUsingOAuth(model?.provider)

    fun registerProvider(providerOrName: dynamic, config: dynamic = undefined) {
        if (jsTypeOf(providerOrName) == "string") {
            require(!missing(config)) { "Provider config is required when registering by name" }
            runtime.registerProvider(providerOrName, config)
            return
        }
        runtime.registerNativeProvider(providerOrName)
    }

    fun unregisterProvider(providerName: String) {
        runtime.unregisterProvider(providerName)
    }

    fun registerVirtualModel(definition: dynamic) {
        runtime.registerVirtualModel(definition)
    }

    fun unregisterVirtualModel(providerName: String, id: String) {
        runtime.unregisterVirtualModel(providerName, id)
    }

    fun getRegisteredProviderConfig(providerName: String): dynamic =
        runtime.getRegisteredProviderConfig(providerName)

    fun getRegisteredNativeProvider(providerName: String): dynamic =
        runtime.getRegisteredNativeProvider(providerName)

    fun getRegisteredProviderIds(): Array<String> =
        runtime.getRegisteredProviderIds()

    private fun authFailure(model: dynamic, error: dynamic): dynamic {
        val message = errorText(error)
        val mapped = if (message == "authHeader requires a resolved API key") {
            "No API key found for \"" + model?.provider + "\""
        } else message
        return json("ok" to false, "error" to mapped)
    }
}
