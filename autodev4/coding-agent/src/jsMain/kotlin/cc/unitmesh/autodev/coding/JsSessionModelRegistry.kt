package cc.unitmesh.autodev.coding

import kotlin.js.Promise
import kotlin.js.json

/** Expose model lookup and invocation, never the host's credential store or mutable runtime. */
internal class JsSessionModelRegistry(
    host: dynamic, guard: () -> Unit, transport: dynamic = undefined, prepared: JsModelRuntime? = null
) {
    // Unhosted registrations live only for this loader generation. No ambient credential lookup.
    val local = prepared ?: if (host == null) JsModelRuntime(json("streamFn" to transport)) else null
    val runtime: dynamic = host ?: local

    private fun modelType(model: dynamic): String = model?.type as? String ?: "chat"

    private fun modelOfType(type: String, provider: String, id: String): dynamic =
        hostMethod("getModelOfType").call(runtime, type, provider, id)

    private fun publicModels(value: dynamic): Array<dynamic> =
        js("Array").from(value ?: js("[]")).unsafeCast<Array<dynamic>>().map(::publicModel).toTypedArray()

    private fun hostMethod(name: String): dynamic {
        val method = runtime[name]
        require(method != null && jsTypeOf(method) == "function") { "Host model runtime does not provide $name" }
        return method
    }

    private fun catalogModel(type: String, model: dynamic): dynamic {
        val given = model?.type as? String
        val provider = model?.provider as? String
        val id = model?.id as? String
        require(!provider.isNullOrBlank() && !id.isNullOrBlank()) { "Expected a catalog model with provider and id" }
        // Chat models omit type. A typed image or classifier must not enter a chat call by shared id.
        require(given == null || given == type) {
            if (type == "chat") "Model $provider/$id is not a chat model" else "Unknown $type model $provider/$id"
        }
        // Resolve only by catalog identity. Caller baseUrl, headers and keys must not select the host model.
        val resolved = if (type == "chat") hostMethod("getModel").call(runtime, provider, id)
            else modelOfType(type, provider, id)
        require(resolved != null && modelType(resolved) == type) { "Unknown $type model $provider/$id" }
        return resolved
    }

    private fun requestOptions(options: dynamic): dynamic {
        val missing = options == null || jsTypeOf(options) == "undefined"
        if (!missing) {
            require(jsTypeOf(options) == "object" && js("Array").isArray(options) != true) { "Expected request options" }
        }
        val request: dynamic = json()
        if (missing) return request
        // Authentication, endpoints and transport callbacks are owned by the catalog runtime.
        for (name in listOf("signal", "sessionId", "timeoutMs", "maxRetries", "maxRetryDelayMs",
            "temperature", "maxTokens", "reasoning", "reasoningEffort", "cacheRetention",
            "aspectRatio", "size", "metadata")) {
            if (options[name] !== undefined) request[name] = options[name]
        }
        return request
    }

    private fun invokeHost(name: String, model: dynamic, context: dynamic, options: dynamic): dynamic =
        hostMethod(name).call(runtime, model, context, requestOptions(options))

    val view: dynamic = guardedContext(json(
        "find" to { provider: String, id: String -> publicModel(runtime.getModel(provider, id)) },
        "getAll" to { publicModels(runtime.getModels()) },
        "getAvailable" to { publicModels(runtime.getAvailableSnapshot()) },
        "getModelsOfType" to { type: String, provider: dynamic ->
            publicModels(hostMethod("getModelsOfType").call(runtime, type, provider))
        },
        "getAvailableOfType" to { type: String, provider: dynamic, options: dynamic ->
            Promise.resolve<dynamic>(hostMethod("getAvailableOfType").call(runtime, type, provider, requestOptions(options)))
                .then { value: dynamic -> publicModels(value) }
        },
        "getModelOfType" to { type: String, provider: String, id: String ->
            publicModel(modelOfType(type, provider, id))
        },
        "classify" to { model: dynamic, context: dynamic, options: dynamic ->
            invokeHost("classify", catalogModel("classifier", model), context, options)
        },
        "generateImages" to { model: dynamic, context: dynamic, options: dynamic ->
            invokeHost("generateImages", catalogModel("image", model), context, options)
        },
        "stream" to { model: dynamic, context: dynamic, options: dynamic ->
            invokeHost("stream", catalogModel("chat", model), context, options)
        },
        "streamSimple" to { model: dynamic, context: dynamic, options: dynamic ->
            invokeHost("streamSimple", catalogModel("chat", model), context, options)
        },
        "complete" to { model: dynamic, context: dynamic, options: dynamic ->
            invokeHost("stream", catalogModel("chat", model), context, options).result()
        }
    ), guard)

    fun clear() { local?.dispose() }
}
