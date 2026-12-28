@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import kotlin.js.json

/**
 * Compose native models, models.json merge, and extension replacement.
 * models.json upserts by type and id. Extension models replace the whole list.
 */
internal class JsProviderOverlay(
    val id: String,
    val native: dynamic,
    val catalog: dynamic,
    val extension: dynamic,
    val transport: dynamic,
    val knownApis: dynamic = undefined,
    val apiProviders: dynamic = undefined,
    private val configValues: JsConfigValues = JsConfigValues(),
) {
    fun composed(): dynamic {
        if (native != null && missing(catalog) && missing(extension) && listsViaGetModels(native)) return native
        val provider: dynamic = json(
            "id" to id,
            "name" to (text(extension?.name) ?: text(catalog?.name) ?: text(native?.name)
                ?: text(extension?.oauth?.name) ?: id),
        )
        val baseUrl = text(extension?.baseUrl) ?: text(catalog?.baseUrl) ?: text(native?.baseUrl)
        if (baseUrl != null) provider.baseUrl = baseUrl
        if (native?.headers != null) provider.headers = native.headers
        provider.auth = composeAuth()
        provider.getModels = { models().filter { modelType(it) == "chat" }.toTypedArray() }
        provider.getAllModels = { models() }
        provider.getModelsOfType = { type: String -> models().filter { modelType(it) == type }.toTypedArray() }
        if (hasFn(extension, "getDefaultModelId") || hasFn(native, "getDefaultModelId")) {
            provider.getDefaultModelId = { defaultModelId() }
        }
        for (name in listOf("chatApis", "imageApis", "classifierApis")) copyField(provider, name)
        for (name in listOf(
            "filterModels", "filterAllModels",
            "fetchDeferred", "cancelDeferred",
        )) passthrough(provider, name)
        if (hasFn(native, "refreshModels") || hasFn(extension, "refreshModels")) {
            if (!hasFn(extension, "refreshModels")) provider.refreshModelsAuth = native?.refreshModelsAuth
            provider.refreshModels = { context: dynamic ->
                startPromise {
                    val base = if (hasFn(native, "refreshModels")) resolve(native.refreshModels(context)) else undefined
                    when {
                        context.signal?.aborted == true -> undefined
                        hasFn(extension, "refreshModels") -> resolve(extension.refreshModels(context))
                        // An explicit model list takes precedence over a base refresh.
                        isArray(extension?.models) -> undefined
                        else -> base
                    }
                }
            }
        }
        if (holdsOperation("image")) {
            provider.generateImages = { model: dynamic, context: dynamic, options: dynamic ->
                dispatchOperation("image", model, context, options)
            }
        }
        if (holdsOperation("classifier")) {
            provider.classify = { model: dynamic, context: dynamic, options: dynamic ->
                dispatchOperation("classifier", model, context, options)
            }
        }
        if (hasFn(native, "getAuth")) {
            provider.getAuth = { target: dynamic, overrides: dynamic ->
                startPromise {
                    val result = resolve(native.getAuth.call(native, target, overrides))
                    decorateAuth(result, overrides?.env, useFallbackKey = true)
                }
            }
        }
        provider.stream = { m: dynamic, c: dynamic, o: dynamic -> streamWith(false, m, c, o) }
        provider.streamSimple = { m: dynamic, c: dynamic, o: dynamic -> streamWith(true, m, c, o) }
        return provider
    }

    fun models(): Array<dynamic> {
        val merged = nativeModels().map { applyCatalogBase(it) }.toMutableList()
        for (definition in definitionsOf(catalog?.models)) {
            val model = fromDefinition(definition, merged, catalog, catalogLayer = true)
            val index = merged.indexOfFirst { modelType(it) == modelType(model) && it.id == model.id }
            if (index >= 0) merged[index] = model else merged.add(model)
        }
        val listed = if (isArray(extension?.models)) {
            definitionsOf(extension.models).map { fromDefinition(it, merged, extension, catalogLayer = false) }
                .toMutableList()
        } else {
            if (extension?.baseUrl != null) merged.map { model ->
                val copy = catalogCopy(model)
                copy.baseUrl = extension.baseUrl
                copy
            }.toMutableList() else merged
        }
        return listed.map { applyOverrides(it) }.toTypedArray()
    }

    fun listsModels(): Boolean = nativeModels().isNotEmpty() || definitionsOf(catalog?.models).isNotEmpty() ||
        definitionsOf(extension?.models).isNotEmpty() ||
        native != null && (hasFn(native, "getModels") || hasFn(native, "getAllModels") ||
            hasFn(native, "getModelsOfType") || isArray(native.models))

    fun chatModels(): Boolean = models().any { modelType(it) == "chat" }

    private fun nativeModels(): Array<dynamic> {
        val source = native ?: return emptyArray()
        val listed: dynamic = when {
            hasFn(source, "getAllModels") -> source.getAllModels()
            hasFn(source, "getModels") -> source.getModels()
            isArray(source.models) -> source.models
            hasFn(source, "getModelsOfType") -> typedModels(source)
            else -> emptyArray<dynamic>()
        }
        if (!isArray(listed)) return emptyArray()
        val models = listed.unsafeCast<Array<dynamic>>().map { catalogCopy(it) }.toMutableList()
        if (!hasFn(source, "getAllModels") && hasFn(source, "getModelsOfType")) {
            for (model in typedModels(source)) {
                if (models.none { modelType(it) == modelType(model) && it.id == model.id }) models.add(catalogCopy(model))
            }
        }
        require(models.all { !text(it?.id).isNullOrBlank() }) { "Provider $id needs a model id" }
        return models.toTypedArray()
    }

    private fun applyCatalogBase(model: dynamic): dynamic {
        val copy = catalogCopy(model)
        if (catalog?.baseUrl != null) copy.baseUrl = catalog.baseUrl
        if (catalog?.compat != null && modelType(copy) == "chat") {
            copy.compat = mergeCompat(copy.compat, catalog.compat)
        }
        if (modelType(copy) == "classifier") {
            val compat = systemOneCompat(catalog?.compat)
            if (compat != null) copy.compat = js("Object").assign(json(), copy.compat ?: json(), compat)
        }
        return copy
    }

    private fun fromDefinition(
        definition: dynamic,
        existing: List<dynamic>,
        layer: dynamic,
        catalogLayer: Boolean,
    ): dynamic {
        val idValue = text(definition?.id)
        require(!idValue.isNullOrBlank()) { "Provider $id needs a model id" }
        val type = modelType(definition)
        val apiHint = text(definition?.api) ?: if (type == "chat") text(layer?.api) else null
        val defaults = if (catalogLayer && type != "chat") {
            existing.find { modelType(it) == type && it.id == idValue }
        } else {
            existing.find { modelType(it) == type && it.id == idValue }
                ?: existing.find { modelType(it) == type && apiHint != null && it.api == apiHint }
                ?: (if (type == "chat") existing.find { modelType(it) == "chat" && it.api == "openai-completions" } else null)
                ?: existing.find { modelType(it) == type }
        }
        val api = text(definition?.api) ?: (if (type == "chat") text(layer?.api) else null) ?: text(defaults?.api)
        require(!api.isNullOrBlank()) {
            if (type == "chat") "Provider $id, model $idValue: no \"api\" specified."
            else "Provider $id, model $idValue: no \"api\" specified. Set it on the $type model."
        }
        checkApiType(idValue, type, api!!)
        val baseUrl = text(definition?.baseUrl) ?: text(layer?.baseUrl) ?: text(defaults?.baseUrl) ?:
            text(catalog?.baseUrl) ?: text(native?.baseUrl)
        require(!baseUrl.isNullOrBlank() || hasFn(extension, "stream") || ownStreamSimple() ||
            hasFn(extension, "classify") || hasFn(extension, "generateImages") || extension?.images != null ||
            extension?.classifiers != null) {
            if (type == "chat") "Provider $id: baseUrl is required when defining custom models."
            else "Provider $id, model $idValue: no \"baseUrl\" specified. Set it on the model or the provider."
        }
        val copy = catalogCopy(definition)
        copy.id = idValue
        copy.name = text(definition?.name) ?: text(defaults?.name) ?: idValue
        copy.api = api
        copy.baseUrl = baseUrl.orEmpty()
        if (type != "chat") copy.type = type
        if (copy.input == null) copy.input = defaults?.input ?: arrayOf("text")
        if (copy.cost == null) copy.cost = defaults?.cost ?: json(
            "input" to 0, "output" to 0, "cacheRead" to 0, "cacheWrite" to 0,
        )
        if (type == "image" && copy.output == null) copy.output = defaults?.output ?: arrayOf("image")
        if (type == "chat" && catalogLayer) {
            val compat = mergeCompat(layer?.compat, copy.compat)
            if (!missing(compat)) copy.compat = compat
        }
        if (type == "classifier" && catalogLayer) {
            val compat = systemOneCompat(layer?.compat)
            if (compat != null || copy.compat != null) {
                copy.compat = js("Object").assign(json(), compat ?: json(), copy.compat ?: json())
            }
        }
        js("delete copy.apiKey; delete copy.authorization")
        return copy
    }

    private fun applyOverrides(model: dynamic): dynamic {
        val table = when (modelType(model)) {
            "image" -> catalog?.imageModelOverrides
            "classifier" -> catalog?.classifierModelOverrides
            else -> catalog?.modelOverrides
        } ?: return model
        val override = table[model.id] ?: return model
        val copy = catalogCopy(model)
        for (name in listOf("name", "reasoning", "input", "contextWindow", "maxTokens", "baseUrl", "output")) {
            val value = override[name]
            if (!missing(value)) copy[name] = value
        }
        if (override.headers != null) copy.headers = mergeHeaders(copy.headers, override.headers)
        if (override.cost != null) copy.cost = js("Object").assign(json(), copy.cost ?: json(), override.cost)
        if (!missing(override.thinkingLevelMap)) {
            copy.thinkingLevelMap = js("Object").assign(
                json(), if (missing(copy.thinkingLevelMap)) json() else copy.thinkingLevelMap, override.thinkingLevelMap,
            )
        }
        if (!missing(override.promptCache)) {
            copy.promptCache = js("Object").assign(
                json(), if (missing(copy.promptCache)) json() else copy.promptCache, override.promptCache,
            )
        }
        if (!missing(override.samplingParams)) {
            copy.samplingParams = js("Object").assign(
                json(), if (missing(copy.samplingParams)) json() else copy.samplingParams, override.samplingParams,
            )
        }
        if (!missing(override.samplingParamsByThinkingLevel)) {
            copy.samplingParamsByThinkingLevel = mergeSamplingByLevel(
                copy.samplingParamsByThinkingLevel, override.samplingParamsByThinkingLevel,
            )
        }
        if (override.compat != null) copy.compat = mergeCompat(copy.compat, override.compat)
        if (override.inputLimits != null) copy.inputLimits = mergeInputLimits(copy.inputLimits, override.inputLimits)
        return copy
    }

    private fun ownStreamSimple(): Boolean =
        hasFn(extension, "streamSimple") && extension.streamSimple !== transport

    private fun ownCallback(name: String): dynamic {
        val callback = if (extension == null) null else extension[name]
        if (callback == null || jsTypeOf(callback) != "function" || callback === transport) return null
        return callback
    }

    private fun implementsApi(model: dynamic): Boolean {
        val source = native ?: return false
        val type = modelType(model)
        val listed = if (type == "image") source.imageApis else if (type == "classifier") source.classifierApis else source.chatApis
        if (listedHas(listed, text(model.api))) return true
        val api = text(model.api) ?: return false
        return nativeModels().any { modelType(it) == type && it.api == api }
    }

    private fun holdsOperation(type: String): Boolean {
        if (type == "image" && (hasFn(native, "generateImages") || hasMap(native?.images) || hasMap(extension?.images))) {
            return true
        }
        if (type == "classifier" && (hasFn(native, "classify") || hasMap(native?.classifiers) || hasMap(extension?.classifiers))) {
            return true
        }
        if (hasFn(extension, "refreshModels")) return true
        if (definitionsOf(catalog?.models).any { modelType(it) == type }) return true
        if (definitionsOf(extension?.models).any { modelType(it) == type }) return true
        return nativeModels().any { modelType(it) == type }
    }

    private fun dispatchOperation(kind: String, model: dynamic, context: dynamic, options: dynamic): dynamic {
        val field = if (kind == "image") "images" else "classifiers"
        val method = if (kind == "image") "generateImages" else "classify"
        val mapped = mappedOperation(field, method, model)
        if (mapped != null) return mapped.first.call(mapped.second, model, context, options)
        if (native != null && implementsApi(model) && hasFn(native, method)) {
            return native[method].call(native, model, context, options)
        }
        val hosted = invokeHostApiProvider(apiProviders, kind, model, context, options)
        if (hosted != null) return hosted
        val message = if (kind == "image") {
            "Provider $id has no image implementation for \"${model?.api}\""
        } else {
            "Provider $id has no classifier implementation for \"${model?.api}\""
        }
        return operationError(kind, model, message)
    }

    private fun mappedOperation(field: String, method: String, model: dynamic): Pair<dynamic, dynamic>? {
        val api = text(model?.api) ?: return null
        val maps = arrayOf(
            if (extension == null) null else extension[field],
            if (native == null) null else native[field],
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

    private fun checkApiType(modelId: String, type: String, api: String) {
        if (implementsType(type, api)) return
        val other = listOf("chat", "image", "classifier").firstOrNull { it != type && implementsType(it, api) } ?: return
        val label = if (other == "image") "an image" else "a $other"
        val hint = if (other == "chat") "Remove \"type\" or set it to \"chat\"" else "Set \"type\": \"$other\""
        throw IllegalArgumentException("Provider $id, model $modelId: \"$api\" is $label API. $hint.")
    }

    private fun implementsType(type: String, api: String): Boolean {
        if (listedHas(if (knownApis == null) null else knownApis[type], api)) return true
        if (type != "chat" && lookupHostApiProvider(apiProviders, type, api) != null) return true
        if (type == "chat" && ownStreamSimple() && text(extension?.api) == api) return true
        if (type == "image" && extension?.images != null && extension.images[api] != null) return true
        if (type == "classifier" && extension?.classifiers != null && extension.classifiers[api] != null) return true
        val listed = when (type) {
            "image" -> native?.imageApis
            "classifier" -> native?.classifierApis
            else -> native?.chatApis
        }
        if (listedHas(listed, api)) return true
        return nativeModels().any { modelType(it) == type && it.api == api }
    }

    private fun streamWith(simple: Boolean, model: dynamic, context: dynamic, options: dynamic): dynamic {
        val api = text(model?.api)
        if (ownStreamSimple() && api != null && api == text(extension?.api)) {
            return extension.streamSimple.call(extension, model, context, options)
        }
        if (native != null && implementsApi(model)) {
            val callback = listOf(
                if (simple) native.streamSimple else native.stream,
                if (simple) native.stream else native.streamSimple,
            ).firstOrNull { it != null && jsTypeOf(it) == "function" }
            require(callback != null) { "Provider $id has no stream callback" }
            return callback.call(native, model, context, options)
        }
        if (jsTypeOf(transport) == "function") return transport(model, context, options)
        if (native == null) {
            val callback = if (simple) {
                ownCallback("streamSimple") ?: ownCallback("stream")
            } else {
                ownCallback("stream") ?: ownCallback("streamSimple")
            }
            if (callback != null) return callback.call(extension, model, context, options)
        }
        error("No API provider registered for api: ${api ?: "unknown"}")
    }

    private fun defaultModelId(): dynamic {
        if (hasFn(extension, "getDefaultModelId")) {
            try {
                val idValue = extension.getDefaultModelId.call(extension)
                if (!missing(idValue)) return idValue
            } catch (_: Throwable) {
            } catch (_: dynamic) { }
        }
        return if (hasFn(native, "getDefaultModelId")) native.getDefaultModelId.call(native) else undefined
    }

    private fun composeAuth(): dynamic {
        val inherited = native?.auth
        val configured = authLayer()
        val oauth = composeOauth(inherited?.oauth)
        val inheritedKey = inherited?.apiKey
        val oauthOnly = inheritedKey == null && missing(configured.apiKey) && oauth != null
        if (inherited == null && configured.apiKey == null && configured.headers == null &&
            configured.authHeader != true && configured.baseUrl == null && oauth == null
        ) return inherited
        val auth: dynamic = json()
        if (!oauthOnly) auth.apiKey = composeApiKey(inheritedKey, configured)
        if (oauth != null) auth.oauth = oauth
        return auth
    }

    private fun composeApiKey(inheritedKey: dynamic, configured: dynamic): dynamic {
        val apiKey: dynamic = js("Object").assign(json(), inheritedKey ?: json("name" to "API key"))
        if (missing(apiKey.name)) apiKey.name = "API key"
        if (!hasFn(apiKey, "login")) {
            apiKey.login = { interaction: dynamic, _: dynamic ->
                startPromise {
                    val key: dynamic = resolve(interaction.prompt(json(
                        "type" to "secret",
                        "message" to "Enter API key",
                    )))
                    json("type" to "api_key", "key" to key)
                }
            }
        }
        apiKey.resolve = { input: dynamic ->
            startPromise {
                val env = requestEnv(input, configured)
                var result: dynamic = undefined
                if (input?.credential != null && !missing(input.credential)) {
                    if (hasFn(inheritedKey, "resolve")) {
                        result = resolve(inheritedKey.resolve.call(inheritedKey, input))
                    } else if (input.credential.key != null) {
                        result = json(
                            "auth" to json("apiKey" to input.credential.key),
                            "env" to (input.credential.env ?: undefined),
                            "source" to "stored credential",
                        )
                    }
                } else if (!missing(configured.apiKey)) {
                    val key = configValues.resolveConfigValueOrThrow(
                        configured.apiKey, "API key for provider \"$id\"", env,
                    )
                    result = if (hasFn(inheritedKey, "resolve")) {
                        resolve(inheritedKey.resolve.call(inheritedKey, js("Object").assign(json(), input ?: json(), json(
                            "credential" to json("type" to "api_key", "key" to key, "env" to env),
                        ))))
                    } else json("auth" to json("apiKey" to key), "source" to "configured API key")
                } else if (hasFn(inheritedKey, "resolve")) {
                    result = resolve(inheritedKey.resolve.call(inheritedKey, input))
                }
                decorateAuth(if (missing(result)) json("auth" to json(), "source" to "registered") else result, env)
            }
        }
        apiKey.check = { input: dynamic ->
            startPromise {
                when {
                    input?.credential == null && !missing(configured.apiKey) -> {
                        val env = requestEnv(input, configured, includeHeaders = false)
                        if (configValues.isConfigValueConfigured(configured.apiKey, env)) {
                            json("type" to "api_key", "source" to "configured API key")
                        } else undefined
                    }
                    hasFn(inheritedKey, "check") -> resolve(inheritedKey.check.call(inheritedKey, input))
                    input?.credential?.key != null -> json("type" to "api_key", "source" to "stored credential")
                    hasFn(inheritedKey, "resolve") -> {
                        val result = resolve(inheritedKey.resolve.call(inheritedKey, input))
                        if (missing(result)) undefined else json("type" to "api_key", "source" to result.source)
                    }
                    else -> undefined
                }
            }
        }
        return apiKey
    }

    private fun composeOauth(inherited: dynamic): dynamic {
        val configured = oauthConfig()
        if (configured != null) return adaptOauth(configured)
        return inherited
    }

    private fun oauthConfig(): dynamic {
        val extensionOauth = extension?.oauth
        if (extensionOauth != null && jsTypeOf(extensionOauth) == "object") return extensionOauth
        val catalogOauth = catalog?.oauth
        if (catalogOauth != null && jsTypeOf(catalogOauth) == "object") return catalogOauth
        return null
    }

    private fun adaptOauth(config: dynamic): dynamic {
        if (hasFn(config, "toAuth") && hasFn(config, "refresh") && hasFn(config, "login")) return config
        val oauth: dynamic = json("name" to (text(config.name) ?: "OAuth"))
        val subscription = config.isSubscription
        if (subscription != null) oauth.isSubscription = subscription
        oauth.login = { interaction: dynamic, _: dynamic ->
            startPromise {
                val credential: dynamic = resolve(config.login(json(
                    "onAuth" to { info: dynamic -> interaction.notify(js("Object").assign(json("type" to "auth_url"), info)) },
                    "onPrompt" to { prompt: dynamic -> interaction.prompt(js("Object").assign(json("type" to "text"), prompt)) },
                    "signal" to interaction.signal,
                )))
                val next: dynamic = js("Object").assign(json(), credential ?: json())
                next.type = "oauth"
                next
            }
        }
        oauth.refresh = { credential: dynamic, signal: dynamic ->
            startPromise {
                val next: dynamic = if (hasFn(config, "refreshToken")) {
                    resolve(config.refreshToken(credential, signal))
                } else credential
                val copy: dynamic = js("Object").assign(json(), next ?: credential)
                copy.type = "oauth"
                copy
            }
        }
        oauth.toAuth = { credential: dynamic ->
            startPromise {
                val key = if (hasFn(config, "getApiKey")) config.getApiKey(credential) else credential?.access
                json("apiKey" to key)
            }
        }
        return oauth
    }

    private suspend fun requestEnv(input: dynamic, configured: dynamic, includeHeaders: Boolean = true): dynamic {
        val env: dynamic = js("Object").assign(json(), input?.credential?.env ?: input?.env ?: json())
        val ctx = input?.ctx
        val values = mutableListOf<dynamic>()
        if (input?.credential == null) values.add(configured?.apiKey)
        if (includeHeaders && configured?.headers != null) {
            val names: Array<String> = js("Object").keys(configured.headers)
            for (name in names) values.add(configured.headers[name])
        }
        if (ctx == null || jsTypeOf(ctx.env) != "function") return env
        for (value in values) {
            if (value !is String) continue
            for (key in configValues.getConfigValueEnvVarNames(value)) {
                if (env[key] != null && env[key] != "") continue
                val found: dynamic = resolve(ctx.env(key))
                if (found != null && jsTypeOf(found) != "undefined" && found != "") env[key] = found
            }
        }
        return env
    }

    private fun decorateAuth(result: dynamic, env: dynamic, useFallbackKey: Boolean = false): dynamic {
        if (missing(result)) return undefined
        val configured = authLayer()
        val auth = js("Object").assign(json(), result.auth ?: json())
        if (useFallbackKey && auth.apiKey == null && configured.apiKey != null) {
            auth.apiKey = configValues.resolveConfigValueOrThrow(configured.apiKey, "API key for provider \"$id\"", env)
        }
        val headerEnv = js("Object").assign(json(), env ?: json(), result.env ?: json())
        val resolvedHeaders = configValues.resolveHeadersOrThrow(configured.headers, "provider \"$id\"", headerEnv)
        var headers = mergeHeaders(auth.headers, resolvedHeaders)
        if (configured.authHeader == true) {
            require(auth.apiKey != null) { "authHeader requires a resolved API key" }
            headers = mergeHeaders(headers, json("Authorization" to ("Bearer ${auth.apiKey}")))
        }
        if (headers != null) auth.headers = headers
        val decorated: dynamic = json("auth" to auth)
        if (result.env != null) decorated.env = result.env
        if (result.source != null) decorated.source = result.source
        return decorated
    }

    private fun authLayer(): dynamic {
        val layer: dynamic = json()
        layer.apiKey = extension?.apiKey ?: catalog?.apiKey
        layer.headers = mergeHeaders(catalog?.headers, extension?.headers)
        layer.authHeader = extension?.authHeader ?: catalog?.authHeader
        layer.baseUrl = extension?.baseUrl ?: catalog?.baseUrl
        return layer
    }

    private fun passthrough(provider: dynamic, name: String) {
        val method = if (native == null) null else native[name]
        if (method != null && jsTypeOf(method) == "function") {
            provider[name] = { a: dynamic, b: dynamic, c: dynamic -> method.call(native, a, b, c) }
        }
    }

    private fun copyField(provider: dynamic, name: String) {
        val listed = (if (native == null) null else native[name])
            ?: if (extension == null) null else extension[name]
            ?: if (catalog == null) null else catalog[name]
        if (!missing(listed)) provider[name] = listed
    }

    private fun catalogCopy(model: dynamic): dynamic {
        val copy = copyModel(model ?: json())
        if (copy.provider == null) copy.provider = id
        return copy
    }
}

/** Pi-compatible composeModelProvider entry. Missing Kotlin must fail in the JS adapter. */
@JsExport
fun jsComposeModelProvider(providerId: String, base: dynamic, modelConfig: dynamic, extension: dynamic): dynamic {
    val catalog = catalogProvider(modelConfig, providerId)
    return JsProviderOverlay(providerId, base, catalog, extension, undefined).composed()
}

private fun catalogProvider(modelConfig: dynamic, providerId: String): dynamic {
    if (modelConfig == null || jsTypeOf(modelConfig) == "undefined") return undefined
    if (jsTypeOf(modelConfig.getProvider) == "function") return modelConfig.getProvider(providerId)
    return modelConfig[providerId] ?: undefined
}

private fun missing(value: dynamic) = value == null || jsTypeOf(value) == "undefined"
private fun text(value: dynamic) = value as? String
private fun modelType(model: dynamic) = text(model?.type) ?: "chat"
private fun hasFn(source: dynamic, name: String) = source != null && jsTypeOf(source[name]) == "function"
private fun isArray(value: dynamic) = value != null && js("Array").isArray(value) == true
private fun listsViaGetModels(source: dynamic) = hasFn(source, "getModels") || isArray(source.models)
private fun definitionsOf(models: dynamic): Array<dynamic> =
    if (isArray(models)) models.unsafeCast<Array<dynamic>>() else emptyArray()
private fun listedHas(listed: dynamic, api: String?) =
    api != null && isArray(listed) && listed.unsafeCast<Array<dynamic>>().any { it == api }

private fun hasMap(value: dynamic): Boolean =
    value != null && jsTypeOf(value) == "object" && js("Array").isArray(value) != true &&
        js("Object").keys(value).length > 0

/** Host-injected image/classifier API lookup. Production never registers a global registry. */
internal fun lookupHostApiProvider(apiProviders: dynamic, kind: String, api: String?): dynamic {
    if (api.isNullOrBlank() || apiProviders == null || jsTypeOf(apiProviders) == "undefined") return null
    val getter = if (kind == "image") apiProviders.getImagesApiProvider else apiProviders.getClassifierApiProvider
    if (jsTypeOf(getter) != "function") return null
    val found = getter.call(apiProviders, api)
    return if (found == null || jsTypeOf(found) == "undefined") null else found
}

internal fun invokeHostApiProvider(
    apiProviders: dynamic,
    kind: String,
    model: dynamic,
    context: dynamic,
    options: dynamic,
): dynamic {
    val found = lookupHostApiProvider(apiProviders, kind, text(model?.api)) ?: return null
    val method = if (kind == "image") "generateImages" else "classify"
    val callback = found[method]
    if (jsTypeOf(callback) != "function") return null
    return callback.call(found, model, context, options)
}

private fun systemOneCompat(compat: dynamic): dynamic {
    if (compat == null || jsTypeOf(compat) == "undefined") return null
    val imageInput = compat.imageInput
    val sendImageOptInHeader = compat.sendImageOptInHeader
    if (missing(imageInput) && missing(sendImageOptInHeader)) return null
    val next: dynamic = json()
    if (!missing(imageInput)) next.imageInput = imageInput
    if (!missing(sendImageOptInHeader)) next.sendImageOptInHeader = sendImageOptInHeader
    return next
}

private fun mergeCompat(base: dynamic, override: dynamic): dynamic {
    if (missing(override)) return base
    val merged: dynamic = js("Object").assign(json(), base ?: json(), override)
    for (key in listOf("openRouterRouting", "vercelGatewayRouting", "chatTemplateKwargs", "chatTemplateArgs")) {
        val baseValue = if (missing(base)) null else base[key]
        val overrideValue = override[key]
        val baseObject = baseValue != null && jsTypeOf(baseValue) == "object"
        val overrideObject = overrideValue != null && jsTypeOf(overrideValue) == "object"
        if (baseObject || overrideObject) {
            merged[key] = js("Object").assign(
                json(),
                if (baseObject) baseValue else json(),
                if (overrideObject) overrideValue else json(),
            )
        }
    }
    return merged
}

private fun mergeSamplingByLevel(base: dynamic, override: dynamic): dynamic {
    if (missing(override)) return base
    val merged: dynamic = js("Object").assign(json(), base ?: json())
    for (level in listOf("off", "minimal", "low", "medium", "high", "xhigh", "max")) {
        val params = override[level]
        if (missing(params)) continue
        val current = if (missing(base) || missing(base[level])) json() else base[level]
        merged[level] = js("Object").assign(json(), current, params)
    }
    return merged
}

private fun mergeInputLimits(base: dynamic, override: dynamic): dynamic {
    if (override == null) return base
    val merged = js("Object").assign(json(), base ?: json(), override)
    if (override.images != null) {
        merged.images = js("Object").assign(json(), base?.images ?: json(), override.images)
        if (override.images.resize != null) {
            merged.images.resize = js("Object").assign(json(), base?.images?.resize ?: json(), override.images.resize)
        }
    }
    return merged
}

private fun operationError(kind: String, model: dynamic, message: String): dynamic {
    val result: dynamic = json(
        "api" to (model?.api ?: "unknown"),
        "provider" to (model?.provider ?: "unknown"),
        "model" to (model?.id ?: "unknown"),
        "stopReason" to "error",
        "errorMessage" to message,
        "timestamp" to js("Date.now()"),
    )
    if (kind == "image") result.output = emptyArray<dynamic>() else result.answers = json()
    return result
}

internal fun collectKnownApis(sources: Collection<dynamic>): dynamic {
    val chat = mutableListOf<String>()
    val image = mutableListOf<String>()
    val classifier = mutableListOf<String>()
    fun add(type: String, api: String?) {
        if (api.isNullOrBlank()) return
        val listed = if (type == "image") image else if (type == "classifier") classifier else chat
        if (api !in listed) listed.add(api)
    }
    for (source in sources) {
        if (source == null || jsTypeOf(source) == "undefined") continue
        listedHasCollect(source.chatApis) { add("chat", it) }
        listedHasCollect(source.imageApis) { add("image", it) }
        listedHasCollect(source.classifierApis) { add("classifier", it) }
        if (source.images != null) {
            val keys: Array<String> = js("Object").keys(source.images)
            for (key in keys) add("image", key)
        }
        if (source.classifiers != null) {
            val keys: Array<String> = js("Object").keys(source.classifiers)
            for (key in keys) add("classifier", key)
        }
        val models: dynamic = when {
            hasFn(source, "getAllModels") -> source.getAllModels()
            hasFn(source, "getModels") -> source.getModels()
            isArray(source.models) -> source.models
            else -> null
        }
        if (isArray(models)) {
            for (model in models.unsafeCast<Array<dynamic>>()) add(modelType(model), text(model?.api))
        }
        if (hasFn(source, "getModelsOfType")) {
            for (type in listOf("chat", "image", "classifier")) {
                val typed = source.getModelsOfType(type)
                if (isArray(typed)) for (model in typed.unsafeCast<Array<dynamic>>()) add(type, text(model?.api))
            }
        }
    }
    return json("chat" to chat.toTypedArray(), "image" to image.toTypedArray(), "classifier" to classifier.toTypedArray())
}

private fun listedHasCollect(listed: dynamic, add: (String) -> Unit) {
    if (!isArray(listed)) return
    for (api in listed.unsafeCast<Array<dynamic>>()) text(api)?.let(add)
}

private fun typedModels(source: dynamic): Array<dynamic> =
    listOf("chat", "image", "classifier").flatMap { type ->
        val listed = source.getModelsOfType(type)
        if (isArray(listed)) listed.unsafeCast<Array<dynamic>>().toList() else emptyList()
    }.toTypedArray()
