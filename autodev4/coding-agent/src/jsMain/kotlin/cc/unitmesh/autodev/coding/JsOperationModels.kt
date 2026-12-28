package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import kotlin.js.Date
import kotlin.js.json

internal fun operationType(model: dynamic): String {
    val type = model?.type as? String
    return if (type.isNullOrBlank()) "chat" else type
}

internal fun requireChatOperation(model: dynamic) {
    val type = operationType(model)
    require(type == "chat") { "Model ${model?.provider}/${model?.id} is not a chat model" }
}

internal fun operationModels(
    providers: Map<String, JsRuntimeProvider>,
    type: String,
    provider: String?,
): Array<dynamic> = listedOperations(providers, provider)
    .filter { operationType(it) == type }
    .map(::copyModel)
    .toTypedArray()

internal fun findOperationModel(
    providers: Map<String, JsRuntimeProvider>,
    type: String,
    provider: String,
    id: String,
): dynamic = listedOperations(providers, provider)
    .firstOrNull { it.id == id && operationType(it) == type }
    ?: undefined

internal fun hasTypedModel(providers: Map<String, JsRuntimeProvider>, provider: String, id: String): Boolean =
    findOperationModel(providers, "image", provider, id) != null ||
        findOperationModel(providers, "classifier", provider, id) != null

internal suspend fun runImageOperation(
    providers: Map<String, JsRuntimeProvider>,
    model: dynamic,
    context: dynamic,
    options: dynamic,
    apiProviders: dynamic = undefined,
    auth: suspend (dynamic, dynamic, dynamic) -> dynamic,
): dynamic = runTyped("image", providers, model, context, options, auth, apiProviders)

internal suspend fun runClassifyOperation(
    providers: Map<String, JsRuntimeProvider>,
    model: dynamic,
    context: dynamic,
    options: dynamic,
    apiProviders: dynamic = undefined,
    auth: suspend (dynamic, dynamic, dynamic) -> dynamic,
): dynamic = runTyped("classifier", providers, model, context, options, auth, apiProviders)

private fun listedOperations(providers: Map<String, JsRuntimeProvider>, provider: String?): List<dynamic> {
    val next = mutableListOf<dynamic>()
    for (record in providers.values) {
        if (provider != null && record.id != provider) continue
        val seen = mutableSetOf<String>()
        for (raw in listedRaw(record)) {
            val type = operationType(raw)
            if (type != "chat" && type != "image" && type != "classifier") continue
            val id = raw?.id as? String ?: continue
            if (id.isBlank() || !seen.add("$type\u0000$id")) continue
            next.add(catalogCopy(record, raw))
        }
    }
    return next
}

private fun listedRaw(record: JsRuntimeProvider): Array<dynamic> {
    val native = record.native
    val listed: dynamic = when {
        native != null && jsTypeOf(native.getAllModels) == "function" -> native.getAllModels()
        native != null && native.models != null && js("Array").isArray(native.models) == true -> native.models
        native != null && jsTypeOf(native.getModels) == "function" -> native.getModels()
        else -> record.config?.models
    }
    if (listed == null || js("Array").isArray(listed) != true) return emptyArray()
    return listed.unsafeCast<Array<dynamic>>()
}

private fun catalogCopy(record: JsRuntimeProvider, model: dynamic): dynamic {
    val copy = js("Object").assign(json(), model, json("provider" to record.id))
    if (copy.api == null) copy.api = record.config?.api ?: record.native?.api
    if (copy.baseUrl == null) copy.baseUrl = record.config?.baseUrl ?: record.native?.baseUrl ?: ""
    if (copy.name == null) copy.name = copy.id
    js("delete copy.apiKey; delete copy.authorization")
    return copy
}

private suspend fun runTyped(
    kind: String,
    providers: Map<String, JsRuntimeProvider>,
    model: dynamic,
    context: dynamic,
    options: dynamic,
    auth: suspend (dynamic, dynamic, dynamic) -> dynamic,
    apiProviders: dynamic,
): dynamic {
    val snapshot = model
    return try {
        throwIfAborted(options?.signal)
        require(operationType(model) == kind) {
            "Model ${model?.provider}/${model?.id} is not ${if (kind == "image") "an image" else "a classifier"} model"
        }
        if (kind == "classifier") {
            require(context?.questions != null) { "Classification needs a classifier context with questions" }
        }
        val provider = model?.provider as? String
        val id = model?.id as? String
        require(!provider.isNullOrBlank() && !id.isNullOrBlank()) { "Expected a catalog model with provider and id" }
        val catalog = findOperationModel(providers, kind, provider, id)
        require(catalog != null) { "Unknown $kind model $provider/$id" }
        if (kind == "classifier") requireClassifierInput(catalog, context)
        val record = providers[provider]
        require(record != null) { "Unknown provider: $provider" }
        val overrides = json("apiKey" to options?.apiKey, "env" to options?.env, "signal" to options?.signal)
        val resolution = auth(catalog, overrides, options?.signal)
        require(resolution != null) { "Provider is not configured: $provider" }
        throwIfAborted(options?.signal)
        val prepared = isolateTypedAuth(auth, catalog, resolution, overrides, options?.signal)
        val (target, request) = record.applyResolved(catalog, options, prepared)
        throwIfAborted(request.signal)
        resolve(dispatchTyped(kind, record, target, context, request, apiProviders))
    } catch (error: Throwable) {
        typedError(kind, snapshot, error, options?.signal?.aborted == true)
    } catch (error: dynamic) {
        typedError(kind, snapshot, error, options?.signal?.aborted == true)
    }
}

private suspend fun isolateTypedAuth(
    auth: suspend (dynamic, dynamic, dynamic) -> dynamic,
    catalog: dynamic,
    resolution: dynamic,
    overrides: dynamic,
    signal: dynamic,
): dynamic {
    // lookupAuth still merges a same-id chat catalog entry. Rebuild headers from provider auth.
    val providerAuth = auth(catalog.provider, overrides, signal)
    val copy = copyAuth(resolution)
    val headers = mergeHeaders(providerAuth?.auth?.headers, catalog.headers)
    if (headers != null) copy.auth.headers = headers else js("delete copy.auth.headers")
    return copy
}

private fun requireClassifierInput(model: dynamic, context: dynamic) {
    val images = context?.images
    if (images == null || js("Array").isArray(images) != true || images.length == 0) return
    val input = model.input
    val accepts = input != null && js("Array").isArray(input) == true &&
        input.unsafeCast<Array<dynamic>>().any { it == "image" }
    require(accepts) { "Model ${model.provider}/${model.id} does not accept image input" }
}

private fun dispatchTyped(
    kind: String,
    record: JsRuntimeProvider,
    model: dynamic,
    context: dynamic,
    options: dynamic,
    apiProviders: dynamic,
): dynamic {
    val field = if (kind == "image") "images" else "classifiers"
    val method = if (kind == "image") "generateImages" else "classify"
    val source = record.native ?: record.config
    val direct = if (source == null) null else source[method]
    if (jsTypeOf(direct) == "function") return direct.call(source, model, context, options)
    val mapped = mappedCall(record, field, method, model)
    if (mapped != null) return mapped.first.call(mapped.second, model, context, options)
    val hosted = invokeHostApiProvider(apiProviders, kind, model, context, options)
    if (hosted != null) return hosted
    val nativeMap = if (record.native == null) null else record.native[field]
    val configMap = if (record.config == null) null else record.config[field]
    if (hasMap(nativeMap) || hasMap(configMap)) {
        error("Provider ${record.id} has no $kind implementation for \"${model.api}\"")
    }
    error(
        if (kind == "image") "Provider ${record.id} does not support image generation"
        else "Provider ${record.id} does not support classification",
    )
}

private fun mappedCall(record: JsRuntimeProvider, field: String, method: String, model: dynamic): Pair<dynamic, dynamic>? {
    val api = model.api as? String ?: return null
    val maps = arrayOf(
        if (record.config == null) null else record.config[field],
        if (record.native == null) null else record.native[field],
    )
    for (map in maps) {
        val entry = if (map == null) null else map[api]
        if (entry == null) continue
        if (jsTypeOf(entry) == "function") return Pair(entry, map)
        val callback = entry[method]
        if (jsTypeOf(callback) == "function") return Pair(callback, entry)
    }
    return null
}

private fun hasMap(value: dynamic): Boolean =
    value != null && jsTypeOf(value) == "object" && js("Array").isArray(value) != true &&
        js("Object").keys(value).length > 0

private fun typedError(kind: String, model: dynamic, error: dynamic, aborted: Boolean): dynamic {
    val result: dynamic = json(
        "api" to (model?.api ?: "unknown"),
        "provider" to (model?.provider ?: "unknown"),
        "model" to (model?.id ?: "unknown"),
        "stopReason" to if (aborted) "aborted" else "error",
        "errorMessage" to (error?.message ?: js("String")(error)),
        "timestamp" to Date.now(),
    )
    if (kind == "image") result.output = emptyArray<dynamic>() else result.answers = json()
    return result
}

private fun throwIfAborted(signal: dynamic) {
    if (signal?.aborted == true) signal.throwIfAborted()
}
