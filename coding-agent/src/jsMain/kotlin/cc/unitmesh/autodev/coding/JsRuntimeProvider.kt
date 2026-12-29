package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import kotlin.js.Promise
import kotlin.js.json

/** In-memory provider record. Credentials stay on the record and never enter catalog copies. */
internal class JsRuntimeProvider(
    val id: String,
    val native: dynamic,
    val config: dynamic,
    private val configValues: JsConfigValues,
) {
    private var refreshed: Array<dynamic>? = null
    private var projected: Array<dynamic>? = null

    fun models(): Array<dynamic> {
        val listed: dynamic = projected ?: refreshed ?: when {
            native != null && jsTypeOf(native.getModels) == "function" -> native.getModels()
            native != null && native.models != null -> native.models
            config?.models == null && hasRefresh() -> emptyArray<dynamic>()
            else -> config?.models
        }
        require(listed != null && js("Array").isArray(listed) == true) { "Provider $id needs model definitions" }
        return listed.unsafeCast<Array<dynamic>>().map { model -> catalogModel(model) }.toTypedArray()
    }

    fun hasStream(): Boolean =
        streamFn(false) != null || streamFn(true) != null

    fun hasRefresh(): Boolean {
        val refresh = native?.refreshModels ?: config?.refreshModels ?: config?.oauth?.modifyModels
        return jsTypeOf(refresh) == "function" || jsTypeOf(config?.oauth?.modifyModels) == "function"
    }

    private fun isOAuthOnly(): Boolean = config?.oauth != null && !hasKey()
    private fun hasKey(): Boolean = config?.apiKey != null

    fun configured(): Boolean {
        if (!hasStream() && models().isEmpty()) return false
        val key = config?.apiKey as? String
        if (key != null) return configValues.isConfigValueConfigured(key)
        if (native != null && native.auth != null) return false
        if (isOAuthOnly()) return false
        return hasStream()
    }

    fun stream(simple: Boolean, model: dynamic, context: dynamic, options: dynamic): dynamic {
        val callback = streamFn(simple) ?: streamFn(!simple)
        require(callback != null) { "Provider $id has no stream callback" }
        val owner = if (native != null && (callback === native.stream || callback === native.streamSimple)) native else config
        return callback.call(owner, model, context, options)
    }

    suspend fun login(type: dynamic, interaction: dynamic, options: dynamic, signal: dynamic): dynamic {
        throwIfAborted(signal)
        val authType = if (type == "oauth") "oauth" else "api_key"
        val method = loginMethod(authType)
        require(credPresent(method) && jsTypeOf(method.login) == "function") {
            "Provider $id does not support $authType login"
        }
        val bound: dynamic = js("Object").assign(json(), interaction ?: json())
        bound.signal = signal
        if (jsTypeOf(interaction?.catchRedirect) == "function") {
            bound.catchRedirect = { request: dynamic -> interaction.catchRedirect(request) }
        }
        val credential = resolveMaybeAbort(method.login.call(method, bound, options), signal)
        throwIfAborted(signal)
        return credCopy(credential)
    }

    suspend fun resolveAuth(
        providerOrModel: dynamic,
        model: dynamic,
        overrides: dynamic,
        signal: dynamic,
        stored: dynamic,
        session: JsCredentialSession,
    ): dynamic {
        throwIfAborted(signal)
        val nativeGetAuth = native?.getAuth
        val resolved = if (native != null && jsTypeOf(nativeGetAuth) == "function") {
            val request: dynamic = js("Object").assign(json(), overrides ?: json())
            request.signal = signal
            resolveMaybeAbort(nativeGetAuth.call(native, providerOrModel, request), signal)
        } else if (native != null) resolveNative(overrides, signal, stored, session)
        else resolveNamed(overrides, signal, stored, session)
        throwIfAborted(signal)
        if (resolved == null) return undefined
        val headers = mergeHeaders(resolved.auth?.headers, model?.headers)
        val auth: dynamic = js("Object").assign(json(), resolved.auth ?: json())
        if (headers != null) auth.headers = headers
        return copyAuth(json(
            "auth" to auth,
            "env" to (resolved.env ?: undefined),
            "source" to (resolved.source ?: undefined),
        ))
    }

    suspend fun check(signal: dynamic, stored: dynamic): dynamic {
        throwIfAborted(signal)
        if (stored?.type == "oauth") {
            return if (oauthMethod() != null) json("type" to "oauth", "source" to "OAuth") else undefined
        }
        if (native == null && config != null) {
            if (stored?.type == "api_key" && credPresent(stored.key)) {
                return json("type" to "api_key", "source" to "stored credential")
            }
            return if (configured()) json("type" to "api_key", "source" to "registered") else undefined
        }
        val checker = apiKeyMethod()?.check
        if (jsTypeOf(checker) == "function") {
            val credential = if (stored?.type == "api_key") stored else undefined
            val checked = resolveMaybeAbort(checker.call(apiKeyMethod(), json(
                "ctx" to offlineAuthContext(),
                "credential" to credential,
                "signal" to signal,
            )), signal)
            throwIfAborted(signal)
            return if (checked == null) undefined else json(
                "type" to (checked.type ?: "api_key"),
                "source" to (checked.source ?: undefined),
            )
        }
        val resolved = resolveAuth(id, undefined, json(), signal, stored, JsCredentialSession(undefined))
        if (resolved == null) {
            if (configured()) return json("type" to "api_key", "source" to "registered")
            return undefined
        }
        return json(
            "type" to if (stored?.type == "oauth") "oauth" else "api_key",
            "source" to (resolved.source ?: "registered"),
        )
    }

    fun applyResolved(model: dynamic, options: dynamic, resolution: dynamic): Pair<dynamic, dynamic> {
        val request: dynamic = js("Object").assign(json(), options ?: json())
        var target = model
        if (resolution != null) {
            val auth = resolution.auth
            if (request.apiKey == null && auth?.apiKey != null) request.apiKey = auth.apiKey
            request.headers = mergeHeaders(auth?.headers, request.headers)
            if (resolution.env != null || request.env != null) {
                request.env = js("Object").assign(json(), resolution.env ?: json(), request.env ?: json())
            }
            if (auth?.baseUrl != null) target = js("Object").assign(json(), model, json("baseUrl" to auth.baseUrl))
        }
        js("delete request.authorization")
        return Pair(target, request)
    }

    fun filterAvailable(models: Array<dynamic>, credential: dynamic): Array<dynamic> {
        val filter = native?.filterModels ?: config?.filterModels
        if (jsTypeOf(filter) != "function") return models
        val owner = native ?: config
        val filtered: dynamic = filter.call(owner, models, credential)
        return if (filtered != null && js("Array").isArray(filtered) == true) {
            filtered.unsafeCast<Array<dynamic>>()
        } else models
    }

    fun filterAllAvailable(models: Array<dynamic>, credential: dynamic): Array<dynamic> {
        val filter = native?.filterAllModels ?: config?.filterAllModels
        if (jsTypeOf(filter) == "function") {
            val filtered = filter.call(native ?: config, models, credential)
            require(js("Array").isArray(filtered) == true) { "Provider $id returned an invalid model filter" }
            return filtered.unsafeCast<Array<dynamic>>()
        }
        val chat = models.filter { operationType(it) == "chat" }.toTypedArray()
        val allowed = filterAvailable(chat, credential).mapTo(mutableSetOf()) { it.id as String }
        return models.filter { operationType(it) != "chat" || it.id in allowed }.toTypedArray()
    }

    suspend fun refreshCatalog(
        credential: dynamic,
        allowNetwork: Boolean,
        generation: Int,
        signal: dynamic,
        publish: (String, Int, dynamic, dynamic) -> Promise<dynamic>,
        stored: dynamic,
    ) {
        val refresh = native?.refreshModels ?: config?.refreshModels
        val modify = config?.oauth?.modifyModels
        if (jsTypeOf(refresh) != "function" && jsTypeOf(modify) != "function") {
            projectOAuth(credential)
            return
        }
        val context: dynamic = json(
            "credential" to (credential ?: undefined),
            "allowNetwork" to allowNetwork,
            "stored" to stored,
            "signal" to signal,
            "baseUrl" to (config?.baseUrl ?: native?.baseUrl),
            "publish" to { publication: dynamic -> publish(id, generation, signal, publication) },
        )
        if (jsTypeOf(refresh) == "function") {
            val owner = if (native != null && refresh === native.refreshModels) native else config
            val result: dynamic = resolveMaybeAbort(refresh.call(owner, context), signal)
            throwIfAborted(signal)
            if (result != null && js("Array").isArray(result) == true) {
                refreshed = result.unsafeCast<Array<dynamic>>().map { catalogModel(it) }.toTypedArray()
            }
        }
        projectOAuth(credential)
    }

    fun oauthActive(stored: dynamic): Boolean = stored?.type == "oauth" && oauthMethod() != null

    fun subscription(): Boolean = oauthMethod()?.isSubscription == true

    fun configuredCatalogAuth(): Boolean =
        (native?.refreshModelsAuth ?: config?.refreshModelsAuth) == "configured"

    fun catalogOAuth(): dynamic {
        val oauth = oauthMethod() ?: return undefined
        return oauthRefresh(oauth)
    }

    suspend fun catalogAuthReady(signal: dynamic, stored: dynamic): Boolean =
        credPresent(check(signal, stored))

    suspend fun catalogApiKeyCredential(stored: dynamic, signal: dynamic): dynamic {
        val method = apiKeyMethod()
        if (credMissing(method)) return undefined
        val credential = if (stored?.type == "api_key") stored else undefined
        val resolver = method.resolve
        if (jsTypeOf(resolver) == "function") {
            val result = resolveMaybeAbort(resolver.call(method, json(
                "ctx" to offlineAuthContext(),
                "credential" to (credential ?: undefined),
                "signal" to signal,
            )), signal)
            if (result == null) return undefined
            val next: dynamic = json("type" to "api_key")
            if (result.auth?.apiKey != null) next.key = result.auth.apiKey
            if (result.env != null) next.env = result.env
            return next
        }
        if (credential?.key != null) return credCopy(credential)
        return if (configured()) json("type" to "api_key") else undefined
    }

    private suspend fun resolveNative(overrides: dynamic, signal: dynamic, stored: dynamic, session: JsCredentialSession): dynamic {
        if (overrides?.apiKey != null && apiKeyMethod() != null) {
            return resolveApiKey(overrides, signal, json(
                "type" to "api_key",
                "key" to overrides.apiKey,
                "env" to (overrides.env ?: undefined),
            ))
        }
        if (stored?.type == "oauth") return resolveOauth(stored, signal, session, overrides)
        if (stored?.type == "api_key" && apiKeyMethod() != null) return resolveApiKey(overrides, signal, stored)
        if (apiKeyMethod() != null) return resolveApiKey(overrides, signal, undefined)
        return if (configured()) json("auth" to json(), "source" to "registered") else undefined
    }

    private suspend fun resolveNamed(overrides: dynamic, signal: dynamic, stored: dynamic, session: JsCredentialSession): dynamic {
        val overrideKey = overrides?.apiKey
        if (overrideKey != null && (!isOAuthOnly())) {
            return namedAuth(overrideKey, overrides, "request")
        }
        if (stored?.type == "oauth") return resolveOauth(stored, signal, session, overrides)
        if (stored?.type == "api_key" && credPresent(stored.key)) {
            val env = js("Object").assign(json(), stored.env ?: json(), overrides?.env ?: json())
            val result = namedAuth(stored.key, json("env" to env), "stored credential")
            if (stored.env != null) result.env = stored.env
            return result
        }
        val requiresKey = config?.authHeader == true
        val configuredKey = config?.apiKey as? String
        if (configuredKey != null) {
            val key = if (requiresKey) {
                configValues.resolveConfigValueOrThrow(configuredKey, "API key for provider \"$id\"", overrides?.env)
            } else configValues.resolveConfigValueUncached(configuredKey, overrides?.env) ?: return undefined
            return namedAuth(key, overrides, "registered")
        }
        if (!configured() && stored == null && config?.oauth == null) return undefined
        return namedAuth(overrides?.apiKey, overrides, "registered")
    }

    private suspend fun resolveApiKey(overrides: dynamic, signal: dynamic, credential: dynamic): dynamic {
        val resolver = apiKeyMethod()?.resolve
        if (jsTypeOf(resolver) != "function") {
            return if (credential?.key != null) json(
                "auth" to json("apiKey" to credential.key),
                "source" to "stored credential",
            ) else if (configured()) json("auth" to json(), "source" to "registered") else undefined
        }
        return resolveMaybeAbort(resolver.call(apiKeyMethod(), json(
            "ctx" to offlineAuthContext(overrides?.env),
            "credential" to (credential ?: undefined),
            "signal" to signal,
        )), signal)
    }

    private suspend fun resolveOauth(stored: dynamic, signal: dynamic, session: JsCredentialSession, overrides: dynamic): dynamic {
        throwIfAborted(signal)
        // Keep refresh persistence running if the caller stops waiting.
        val pending = startPromise { completeOauth(stored, signal, session, overrides) }
        return awaitCaller(pending, signal)
    }

    private suspend fun completeOauth(stored: dynamic, signal: dynamic, session: JsCredentialSession, overrides: dynamic): dynamic {
        val oauth = oauthMethod() ?: return undefined
        var credential = stored
        val minimum = oauthValidity(overrides)
        if (oauthExpired(credential, minimum)) {
            val refreshed = session.refreshOAuth(id, oauthRefresh(oauth), signal) { current ->
                oauthExpired(current, minimum)
            }
            if (credMissing(refreshed)) return undefined
            credential = refreshed
            // The five-minute window triggers refresh; an explicit caller minimum is a contract.
            if (explicitMinOAuthValidity(overrides) && oauthExpired(credential, minimum)) {
                throw Exception("OAuth refresh returned a token that expires too soon for $id")
            }
        }
        val auth = oauthAuth(oauth, credential)
        return json("auth" to auth, "source" to "OAuth")
    }

    private suspend fun awaitCaller(pending: Promise<dynamic>, signal: dynamic): dynamic {
        if (credMissing(signal)) return credAwait(pending)
        val raced: Promise<dynamic> = Promise { resolveGate, rejectGate ->
            var settled = false
            val finish: (dynamic) -> Unit = { value ->
                if (!settled) {
                    settled = true
                    resolveGate(value)
                }
            }
            val fail: (dynamic) -> Unit = { error ->
                if (!settled) {
                    settled = true
                    rejectGate(error)
                }
            }
            val onAbort: () -> Unit = {
                pending.catch { undefined }
                fail(credAbortReason(signal))
            }
            signal.addEventListener("abort", onAbort, json("once" to true))
            pending.then<dynamic>({ value ->
                signal.removeEventListener("abort", onAbort)
                finish(value)
                null
            }, { error ->
                signal.removeEventListener("abort", onAbort)
                fail(error)
                null
            })
            if (signal.aborted == true) onAbort()
        }
        return credAwait(raced)
    }

    private fun namedAuth(apiKey: dynamic, overrides: dynamic, source: String): dynamic {
        var headers = configValues.resolveHeadersOrThrow(config?.headers, "provider \"$id\"", overrides?.env)
        val key = apiKey ?: overrides?.apiKey
        if (config?.authHeader == true) {
            require(key != null) { "authHeader requires a resolved API key" }
            val token = key as? String ?: js("String")(key) as String
            headers = mergeHeaders(headers, json("Authorization" to ("Bearer $token")))
        }
        val auth: dynamic = json()
        if (key != null) auth.apiKey = key
        if (headers != null) auth.headers = headers
        return json("auth" to auth, "source" to source)
    }

    private fun loginMethod(type: String): dynamic {
        if (type == "oauth") {
            val oauth = config?.oauth
            if (oauth != null && jsTypeOf(oauth.login) == "function") {
                return json("login" to { interaction: dynamic, _: dynamic ->
                    startPromise {
                        val credential: dynamic = resolve(oauth.login(json(
                            "onAuth" to { info: dynamic -> interaction.notify(js("Object").assign(json("type" to "auth_url"), info)) },
                            "onPrompt" to { prompt: dynamic -> interaction.prompt(js("Object").assign(json("type" to "text"), prompt)) },
                            "signal" to interaction.signal,
                        )))
                        val next: dynamic = js("Object").assign(json(), credential ?: json())
                        next.type = "oauth"
                        next
                    }
                })
            }
            return native?.auth?.oauth
        }
        val nativeKey = native?.auth?.apiKey
        if (nativeKey != null && jsTypeOf(nativeKey.login) == "function") return nativeKey
        if (isOAuthOnly()) return undefined
        return json("login" to { interaction: dynamic, _: dynamic ->
            startPromise {
                val key: dynamic = if (jsTypeOf(interaction?.prompt) == "function") {
                    resolve(interaction.prompt(json("type" to "secret", "message" to "Enter API key")))
                } else undefined
                val stored = if (credPresent(key)) key else (config?.apiKey as? String)?.let {
                    if (configValues.isCommandConfigValue(it) || configValues.getConfigValueEnvVarNames(it).isNotEmpty()) {
                        undefined
                    } else configValues.resolveConfigValue(it)
                }
                require(credPresent(stored)) { "API key login needs a secret" }
                json("type" to "api_key", "key" to stored)
            }
        })
    }

    private fun apiKeyMethod(): dynamic = native?.auth?.apiKey ?: if (native != null) null else namedApiKey()

    private fun namedApiKey(): dynamic {
        if (isOAuthOnly()) return undefined
        return json("name" to "API key")
    }

    private fun oauthMethod(): dynamic = native?.auth?.oauth ?: config?.oauth

    private fun oauthRefresh(oauth: dynamic): dynamic {
        if (jsTypeOf(oauth.refresh) == "function") return oauth
        return json("refresh" to { credential: dynamic, signal: dynamic ->
            startPromise {
                val next: dynamic = resolve(oauth.refreshToken(credential, signal))
                val copy: dynamic = js("Object").assign(json(), next ?: credential)
                copy.type = "oauth"
                copy
            }
        })
    }

    private suspend fun oauthAuth(oauth: dynamic, credential: dynamic): dynamic {
        val auth: dynamic = if (jsTypeOf(oauth.toAuth) == "function") {
            resolve(oauth.toAuth(credential))
        } else {
            val key = if (jsTypeOf(oauth.getApiKey) == "function") oauth.getApiKey(credential) else credential?.access
            json("apiKey" to key)
        }
        return configuredOauthAuth(auth, credential)
    }

    private fun configuredOauthAuth(auth: dynamic, credential: dynamic): dynamic {
        if (auth == null || jsTypeOf(auth) == "undefined") return auth
        val copy: dynamic = js("Object").assign(json(), auth)
        val headersFromConfig = configValues.resolveHeadersOrThrow(config?.headers, "provider \"$id\"", credential?.env)
        var headers = mergeHeaders(copy.headers, headersFromConfig)
        if (config?.authHeader == true) {
            require(copy.apiKey != null) { "authHeader requires a resolved API key" }
            val token = copy.apiKey as? String ?: js("String")(copy.apiKey) as String
            headers = mergeHeaders(headers, json("Authorization" to ("Bearer $token")))
        }
        if (headers != null) copy.headers = headers
        return copy
    }

    private fun projectOAuth(credential: dynamic) {
        val modify = config?.oauth?.modifyModels
        projected = if (credential?.type == "oauth" && jsTypeOf(modify) == "function") {
            val models = refreshed ?: modelsWithoutProjection()
            val next: dynamic = modify.call(config.oauth, models, credential)
            if (next != null && js("Array").isArray(next) == true) next.unsafeCast<Array<dynamic>>() else null
        } else null
    }

    private fun modelsWithoutProjection(): Array<dynamic> {
        val listed: dynamic = config?.models ?: emptyArray<dynamic>()
        return listed.unsafeCast<Array<dynamic>>().map { model -> catalogModel(model) }.toTypedArray()
    }

    private fun catalogModel(model: dynamic): dynamic {
        val idValue = model?.id as? String
        require(!idValue.isNullOrBlank()) { "Provider $id needs a model id" }
        val copy: dynamic = js("Object").assign(json(), model, json("provider" to id))
        if (copy.api == null) copy.api = config?.api ?: native?.api
        if (copy.baseUrl == null) copy.baseUrl = config?.baseUrl ?: native?.baseUrl ?: ""
        js("delete copy.apiKey; delete copy.authorization")
        return copy
    }

    private fun streamFn(simple: Boolean): dynamic {
        val source = native ?: config
        val named = if (simple) source?.streamSimple else source?.stream
        return if (named != null && jsTypeOf(named) == "function") named else null
    }
}

internal fun mergeHeaders(base: dynamic, override: dynamic): dynamic {
    if (base == null && override == null) return undefined
    val merged: dynamic = js("Object").assign(json(), base ?: json())
    if (override == null) return merged
    val names: Array<String> = js("Object").keys(override)
    for (name in names) {
        val lower = name.lowercase()
        val existing: Array<String> = js("Object").keys(merged)
        for (prior in existing) if (prior.lowercase() == lower) js("delete merged[prior]")
        merged[name] = override[name]
    }
    return merged
}

internal fun copyModel(model: dynamic): dynamic =
    if (model == null) model else js("Object").assign(json(), model)

internal fun isolateConfig(config: dynamic): dynamic {
    if (config == null) return config
    val copy: dynamic = js("Object").assign(json(), config)
    if (copy.models != null && js("Array").isArray(copy.models) == true) {
        val models: Array<dynamic> = copy.models.unsafeCast<Array<dynamic>>()
        copy.models = models.map { model -> js("Object").assign(json(), model) }.toTypedArray()
    }
    if (copy.headers != null) copy.headers = js("Object").assign(json(), copy.headers)
    return copy
}

internal fun copyAuth(result: dynamic): dynamic {
    if (result == null || jsTypeOf(result) == "undefined") return undefined
    val auth: dynamic = js("Object").assign(json(), result.auth ?: json())
    if (auth.headers != null) auth.headers = js("Object").assign(json(), auth.headers)
    val copy: dynamic = json("auth" to auth)
    if (result.env != null) copy.env = js("Object").assign(json(), result.env)
    if (result.source != null) copy.source = result.source
    return copy
}

/** Auth context that never reads process environment or credential files. */
internal fun offlineAuthContext(env: dynamic = undefined): dynamic = json(
    "env" to { name: String ->
        val overlay = env
        val value = if (overlay == null || jsTypeOf(overlay) == "undefined") null else overlay[name]
        Promise.resolve<dynamic>(if (value == null || jsTypeOf(value) == "undefined" || value == "") null else value)
    },
    "fileExists" to { _: String -> Promise.resolve(false) },
)

internal suspend fun resolveMaybeAbort(value: dynamic, signal: dynamic): dynamic {
    throwIfAborted(signal)
    if (signal == null || jsTypeOf(signal) == "undefined") return resolve(value)
    val pending = Promise.resolve<dynamic>(value)
    lateinit var onAbort: () -> Unit
    val cancelled = Promise<dynamic> { _, reject ->
        onAbort = {
            val reason = signal.reason
            reject(Exception(js("String")(reason ?: "Aborted") as String))
        }
        if (signal.aborted == true) onAbort()
        else signal.addEventListener("abort", onAbort, json("once" to true))
    }
    try {
        val resolved = resolve(js("Promise").race(js("Array").of(pending, cancelled)))
        throwIfAborted(signal)
        return resolved
    } finally {
        signal.removeEventListener("abort", onAbort)
    }
}

private fun copyHeaders(headers: dynamic): dynamic =
    if (headers == null) null else js("Object").assign(json(), headers)

private fun throwIfAborted(signal: dynamic) {
    if (signal?.aborted == true) signal.throwIfAborted()
}

private fun oauthValidity(overrides: dynamic): Int {
    val requested = (overrides?.minOAuthValidityMs as? Number)?.toInt() ?: 0
    return maxOf(5 * 60 * 1000, requested)
}

private fun explicitMinOAuthValidity(overrides: dynamic): Boolean =
    overrides != null && jsTypeOf(overrides.minOAuthValidityMs) != "undefined"
