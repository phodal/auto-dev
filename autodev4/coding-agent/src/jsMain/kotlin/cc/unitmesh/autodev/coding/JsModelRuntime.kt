@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import cc.unitmesh.autodev.ai.JsEventStream
import cc.unitmesh.autodev.ai.identity.ClientIdentityTarget
import cc.unitmesh.autodev.ai.identity.getOpenCodeSessionHeaders
import kotlin.js.Date
import kotlin.js.Promise
import kotlin.js.asDynamic
import kotlin.js.json

private fun missing(options: dynamic, name: String): Boolean {
    val value = options[name]
    return value == null || jsTypeOf(value) == "undefined"
}

// Injected modelsStore wins. Disk access happens only through an explicit opener.
private fun modelsStoreFromOptions(options: dynamic): dynamic {
    if (options == null || jsTypeOf(options) == "undefined") return undefined
    if (!missing(options, "modelsStore")) return options.modelsStore
    if (missing(options, "modelsStorePath")) return undefined
    val opener = options.openModelsStore
    require(jsTypeOf(opener) == "function") { "Disk model store is not supported" }
    val path = options.modelsStorePath as? String
    require(!path.isNullOrEmpty()) { "modelsStorePath must be a path" }
    val opened = opener.call(options, path)
    require(opened != null && jsTypeOf(opened.then) != "function" &&
        jsTypeOf(opened.read) == "function" && jsTypeOf(opened.write) == "function" &&
        jsTypeOf(opened.delete) == "function"
    ) { "openModelsStore must return a models store" }
    return opened
}

/** Live, read-only model queries are separate from the published session snapshot. */
@JsExport
class JsRuntimeModels internal constructor(private val runtime: JsModelRuntime) {
    fun getAvailable(provider: dynamic, options: dynamic): Promise<dynamic> =
        startPromise { runtime.listAvailable(provider as? String, options, chatOnly = true) }

    fun getAvailableOfType(type: String, provider: dynamic, options: dynamic): Promise<dynamic> = startPromise {
        runtime.listAvailable(provider as? String, options).filter { operationType(it) == type }.toTypedArray()
    }

    fun getAllAvailable(provider: dynamic, options: dynamic): Promise<dynamic> =
        startPromise { runtime.listAvailable(provider as? String, options) }
}

/** Offline model runtime. Env credentials and network discovery stay disabled. */
@JsExport
class JsModelRuntime(options: dynamic) {
    private val lifetime = js("new AbortController()")
    private val transport: dynamic = options?.streamFn
    private val apiProviders: dynamic = options?.apiProviders
    private val publications = JsModelPublications(modelsStoreFromOptions(options))
    private val providers = linkedMapOf<String, JsRuntimeProvider>()
    private val builtins = linkedMapOf<String, dynamic>()
    private val natives = linkedMapOf<String, dynamic>()
    private val configs = linkedMapOf<String, dynamic>()
    private val catalogs = linkedMapOf<String, dynamic>()
    private var catalogError: String? = null
    private val catalogLoader: dynamic = options?.catalogLoader
    private var catalogSeq = 0
    private val compositionErrors = linkedMapOf<String, String>()
    private val virtuals = JsVirtualRouter { provider, id -> physical(provider, id) ?: undefined }
    private val virtualDefinitions = linkedMapOf<String, dynamic>()
    internal val registrationLeases = RegistrationLeases<RegistrationKey, RegistrationSnapshot>(RegistrationSnapshot::same)
    private var closed = false
    private var catalog: Map<String, Map<String, dynamic>> = emptyMap()
    private var all: Array<dynamic> = emptyArray()
    private var operations: Array<dynamic> = emptyArray()
    private var available: Array<dynamic> = emptyArray()
    private val credentials = JsCredentialSession(options?.credentials)
    private val configValues: JsConfigValues = when (val capability = options?.configValues) {
        null, undefined -> JsConfigValues()
        is JsConfigValues -> capability
        else -> error("configValues must be a ConfigValues instance")
    }
    private val configured = linkedSetOf<String>()
    private val stored = linkedMapOf<String, String>()
    private val auth = linkedMapOf<String, dynamic>()
    private val approved = linkedMapOf<String, MutableSet<String>>()
    private val availability = AvailabilityPassGate()
    val models = JsRuntimeModels(this)
    private var registrationEpoch = 0
    private val registrationOptions = json("allowNetwork" to false)
    private var registrationQueued = false
    private var registrationRefreshEpoch = 0
    private var registrationRefreshInFlight: Promise<dynamic>? = null
    private val ready: Promise<dynamic>
    private val sync = JsCredentialSync(credentials, lifetime, publications, { id -> providers[id] }) { providerId, signal ->
        synchronizeProvider(providerId, signal)
    }

    init {
        val opts = options ?: json()
        require(opts.allowModelNetwork != true) { "Network model discovery is not supported" }
        require(missing(opts, "authPath")) { "Disk credential storage is not supported" }
        require(missing(opts, "catalogBaseUrl")) { "Remote catalog lookup is not supported" }
        if (opts.builtinProviders != null) {
            require(js("Array").isArray(opts.builtinProviders) == true) { "Expected a list of built-in providers" }
            for (provider in opts.builtinProviders.unsafeCast<Array<dynamic>>()) {
                val id = provider?.id as? String
                require(!id.isNullOrBlank() && id !in builtins) { "Expected a unique built-in provider id" }
                builtins[id] = provider
                natives[id] = provider
            }
        }
        val loaded = catalogFromOptions(opts)
        catalogError = catalogErrorText(loaded.getError())
        for (id in loaded.getProviderIds()) catalogs[id] = loaded.getProvider(id)
        for (id in builtins.keys + catalogs.keys) bindProvider(id, strict = false)
        opts.signal?.throwIfAborted?.call(opts.signal)
        rebuild()
        ready = startPromise {
            warmup(opts.signal)
            undefined
        }
    }

    fun startup(): Promise<dynamic> = ready

    fun registerProvider(providerOrName: dynamic, config: dynamic = undefined) {
        ensureOpen()
        if (jsTypeOf(providerOrName) != "string") {
            registerNativeProvider(providerOrName)
            return
        }
        val id = providerOrName as String
        require(id.isNotBlank() && config != null) { "Expected a named provider" }
        require(config.streamSimple == null || config.api != null) {
            "Provider $id: \"api\" is required when registering streamSimple."
        }
        val previous = configs[id]
        // Validate before merging. A previous registration must not mask a malformed replacement.
        if (previous != null) overlayOf(id, natives[id], catalogs[id], config).models()
        val effective = js("Object").assign(json(), previous ?: json())
        val keys: Array<String> = js("Object").keys(config)
        for (key in keys) if (config[key] !== undefined) effective[key] = config[key]
        val isolated = isolateOverlayConfig(effective)
        val native = natives[id]
        if (native == null) {
            val catalogModels = catalogs[id]?.models
            val hasCatalog = js("Array").isArray(catalogModels) == true && catalogModels.length > 0
            val hasModels = js("Array").isArray(isolated.models) == true
            val hasRefresh = jsTypeOf(isolated.refreshModels) == "function"
            val hasStream = jsTypeOf(isolated.streamSimple) == "function" || jsTypeOf(isolated.stream) == "function"
            require(hasModels || hasCatalog || hasRefresh || hasStream) {
                "Provider $id needs model definitions"
            }
            // Catalog-less stream callbacks still need an array so rebuild can list the provider.
            if (!hasModels && !hasCatalog && !hasRefresh) isolated.models = emptyArray<dynamic>()
        }
        replaceProvider(id, native, isolated, strict = true)
    }

    fun registerNativeProvider(provider: dynamic) {
        ensureOpen()
        val id = provider?.id as? String
        require(!id.isNullOrBlank()) { "Provider id must not be empty." }
        val overlay = JsProviderOverlay(id, provider, null, null, transport, apiProviders = apiProviders, configValues = configValues)
        require(overlay.listsModels()) { "Provider $id needs model definitions" }
        val streams = jsTypeOf(provider.stream) == "function" || jsTypeOf(provider.streamSimple) == "function" ||
            jsTypeOf(configs[id]?.stream) == "function" || jsTypeOf(configs[id]?.streamSimple) == "function" ||
            jsTypeOf(transport) == "function"
        require(!overlay.chatModels() || streams) { "Provider $id needs a stream callback" }
        replaceProvider(id, provider, null, strict = catalogs[id] == null)
    }

    fun unregisterProvider(providerId: String) {
        ensureOpen()
        replaceProvider(providerId, builtins[providerId], null, strict = false)
    }

    fun getProvider(providerId: String): dynamic {
        val native = natives[providerId]
        val catalog = catalogs[providerId]
        val config = configs[providerId]
        if (native == null && catalog == null && config == null) return undefined
        if (compositionErrors.containsKey(providerId) && native == null) return undefined
        if (compositionErrors.containsKey(providerId) && native != null) return native
        return overlayOf(providerId, native, catalog, config).composed()
    }

    fun getProviders(): Array<dynamic> = providers.keys.map { getProvider(it) }.toTypedArray()

    fun getRegisteredNativeProvider(providerId: String): dynamic =
        if (natives[providerId] === builtins[providerId]) undefined else natives[providerId] ?: undefined

    fun getRegisteredProviderConfig(providerId: String): dynamic =
        if (configs.containsKey(providerId)) isolateOverlayConfig(configs[providerId]) else undefined

    fun getRegisteredProviderIds(): Array<String> =
        (configs.keys + natives.keys.filter { natives[it] !== builtins[it] }).toTypedArray()

    fun getProviderAuthStatus(providerId: String): dynamic {
        if (credentials.hasRuntimeApiKey(providerId)) return json("configured" to true, "source" to "runtime")
        if (providerId in stored) return json("configured" to (providerId in configured), "source" to "stored")
        val overlay = configs[providerId]?.apiKey
        val key = overlay ?: catalogs[providerId]?.apiKey
        if (key is String) {
            if (!configValues.isConfigValueConfigured(key)) return json("configured" to false)
            if (configValues.isCommandConfigValue(key)) {
                return json("configured" to true, "source" to "models_json_command")
            }
            val names = configValues.getConfigValueEnvVarNames(key)
            if (names.isNotEmpty()) {
                return json("configured" to true, "source" to "environment", "label" to names.joinToString(", "))
            }
            return json("configured" to true, "source" to if (overlay != null) "fallback" else "models_json_key")
        }
        val check = auth[providerId] ?: return json("configured" to false)
        return json("configured" to true, "source" to "environment", "label" to check.source)
    }

    fun getCompatibilityRequestConfig(model: dynamic): dynamic {
        val provider = model.provider as String
        val base = catalogs[provider]
        val extension = configs[provider]
        val headers = configValues.resolveHeadersOrThrow(
            mergeHeaders(base?.headers, extension?.headers), "provider \"$provider\"",
        )
        val configured = mergeHeaders(headers, configuredModelHeaders(model, undefined))
        return json(
            "headers" to (mergeHeaders(model?.headers, configured) ?: undefined),
            "authHeader" to (extension?.authHeader ?: base?.authHeader ?: false),
        )
    }

    fun streamDeferred(model: dynamic, handle: dynamic, options: dynamic = undefined): dynamic =
        openStream(model, null, options, allowAdHoc = false) { requested, target, _, request ->
            val prepared = prepareDeferred(requested, target.model, request)
            val fetch = prepared.provider.fetchDeferred
            require(jsTypeOf(fetch) == "function") {
                "Provider ${prepared.model.provider} does not support deferred responses"
            }
            fetch.call(prepared.provider, prepared.model, handle, prepared.options)
        }

    fun fetchDeferred(model: dynamic, handle: dynamic, options: dynamic = undefined): Promise<dynamic> =
        streamDeferred(model, handle, options).result().unsafeCast<Promise<dynamic>>()

    fun cancelDeferred(model: dynamic, handle: dynamic, options: dynamic = undefined): Promise<dynamic> = startPromise {
        ensureOpen()
        val prepared = prepareDeferred(model, lookup(model, allowAdHoc = false).model, options)
        val cancel = prepared.provider.cancelDeferred
        require(cancel != null && jsTypeOf(cancel) == "function") {
            "Provider ${prepared.model.provider} does not support deferred responses"
        }
        resolve(cancel.call(prepared.provider, prepared.model, handle, prepared.options))
        undefined
    }

    fun registerVirtualModel(definition: dynamic) {
        ensureOpen()
        val provider = definition?.provider as? String
        val id = definition?.id as? String
        require(!provider.isNullOrBlank() && !id.isNullOrBlank()) {
            "Virtual model provider and id must not be empty."
        }
        val existing = physical(provider, id)
        require(existing == null) { "Virtual model $provider/$id conflicts with a physical model." }
        virtuals.register(definition)
        virtualDefinitions["$provider/$id"] = definition
        publishVirtualChange(provider, id, true)
    }

    fun unregisterVirtualModel(provider: String, id: String) {
        ensureOpen()
        virtuals.unregister(provider, id)
        virtualDefinitions.remove("$provider/$id")
        publishVirtualChange(provider, id, false)
    }

    internal fun leaseClosed(): Boolean = closed

    internal fun peekProviderLease(id: String): RegistrationSnapshot? {
        val native = natives[id]
        val config = configs[id]
        if (native == null && config == null) return null
        return RegistrationSnapshot(native, config)
    }

    internal fun restoreProviderLease(id: String, native: dynamic, config: dynamic) {
        if (closed) return
        replaceProvider(id, native, config, strict = false)
    }

    internal fun peekVirtualLease(provider: String, id: String): dynamic =
        virtualDefinitions["$provider/$id"]

    internal fun restoreVirtualLease(provider: String, id: String, definition: dynamic) {
        if (closed) return
        virtuals.unregister(provider, id)
        virtualDefinitions.remove("$provider/$id")
        if (definition != null && jsTypeOf(definition) != "undefined") {
            virtuals.register(definition)
            virtualDefinitions["$provider/$id"] = definition
        }
        publishVirtualChange(provider, id, definition != null)
    }

    private fun publishVirtualChange(provider: String, id: String, added: Boolean) {
        updateVirtualSelection(provider, id, added)
        // Physical providers keep auth, but an in-flight full pass must not publish the old catalog.
        if (providers[provider] != null) availability.invalidate(provider)
        rebuild()
    }

    private fun updateVirtualSelection(provider: String, id: String, added: Boolean) {
        if (providers[provider] == null) {
            invalidateProvider(provider)
        } else {
            val allowed = approved[provider] ?: return
            if (added && configured.contains(provider)) allowed.add(id) else allowed.remove(id)
        }
    }

    private fun invalidateProvider(id: String) {
        availability.invalidate(id)
        sync.invalidateRefresh(id)
        configured.remove(id)
        auth.remove(id)
        approved.remove(id)
    }

    fun getModel(provider: String, id: String): dynamic {
        return virtuals.get(provider, id) ?: physical(provider, id) ?: undefined
    }

    fun getModels(provider: dynamic = undefined): Array<dynamic> {
        val wanted = provider as? String
        return all.filter { wanted == null || it.provider == wanted }.map(::copyModel).toTypedArray()
    }

    fun getPhysicalModel(provider: String, id: String): dynamic = copyModel(physical(provider, id) ?: undefined)

    fun getAvailableSnapshot(): Array<dynamic> = available.map(::copyModel).toTypedArray()

    fun getAvailable(provider: dynamic = undefined, options: dynamic = undefined): Promise<dynamic> = startPromise {
        ensureOpen()
        resolve(ready)
        val signal = combine(options?.signal)
        throwIfAborted(signal)
        val wanted = provider as? String
        if (wanted == null) {
            refreshAllAvailability(signal)
            return@startPromise getAvailableSnapshot()
        }
        val query = availability.beginQuery()
        try {
            val result = resolve(models.getAvailable(wanted, options))
            throwIfAborted(signal)
            availability.acceptSuccess(query)
            result
        } catch (error: dynamic) {
            availability.acceptFailure(query, signal?.aborted == true, availabilityErrorText(error))
            throw error
        }
    }

    fun getModelsOfType(type: String, provider: dynamic = undefined): Array<dynamic> {
        if (type == "chat") return getModels(provider)
        val wanted = provider as? String
        return operations.filter { operationType(it) == type && (wanted == null || it.provider == wanted) }.toTypedArray()
    }

    fun getModelOfType(type: String, provider: String, id: String): dynamic {
        if (type == "chat") return getModel(provider, id)
        return operations.firstOrNull { operationType(it) == type && it.provider == provider && it.id == id } ?: undefined
    }

    fun getAllModels(provider: dynamic = undefined): Array<dynamic> {
        val chat = getModels(provider)
        val images = getModelsOfType("image", provider)
        val classifiers = getModelsOfType("classifier", provider)
        return (chat.toList() + images.toList() + classifiers.toList()).toTypedArray()
    }

    fun getAvailableOfType(type: String, provider: dynamic = undefined, options: dynamic = undefined): Promise<dynamic> =
        models.getAvailableOfType(type, provider, options)

    fun getAllAvailable(provider: dynamic = undefined, options: dynamic = undefined): Promise<dynamic> =
        models.getAllAvailable(provider, options)

    internal suspend fun listAvailable(wanted: String?, options: dynamic, chatOnly: Boolean = false): Array<dynamic> {
        ensureOpen()
        resolve(ready)
        val signal = combine(options?.signal)
        throwIfAborted(signal)
        val result = mutableListOf<dynamic>()
        for (id in providerIds()) {
            if (wanted != null && id != wanted) continue
            result.addAll(queryAvailable(id, signal, chatOnly))
        }
        return result.toTypedArray()
    }

    private suspend fun queryAvailable(id: String, signal: dynamic, chatOnly: Boolean): List<dynamic> {
        // Retry once if the provider record changes while credentials or auth are in flight.
        repeat(2) { attempt ->
            val record = providers[id]
            if (record == null) return virtuals.list(id).map(::copyModel)
            val credential = credentials.read(id, signal)
            throwIfAborted(signal)
            if (chatOnly) {
                val checked = inspect(id, signal, credential)
                throwIfAborted(signal)
                if (providers[id] !== record) {
                    if (attempt == 0) return@repeat
                    return emptyList()
                }
                return checked?.models?.map(::copyModel) ?: emptyList()
            }
            val status = record.check(signal, credential)
            throwIfAborted(signal)
            if (providers[id] !== record) {
                if (attempt == 0) return@repeat
                return emptyList()
            }
            if (status == null) return emptyList()
            val models = getAllModels(id).map(::copyModel).toTypedArray()
            return record.filterAllAvailable(models, credential).map(::copyModel)
        }
        return emptyList()
    }

    fun generateImages(model: dynamic, context: dynamic, options: dynamic = undefined): Promise<dynamic> = startPromise {
        val signal = combine(options?.signal)
        runImageOperation(providers, model, context, requestOptions(options, signal), apiProviders) { target, overrides, requestSignal ->
            ensureOpen()
            lookupAuth(target, overrides, requestSignal)
        }
    }

    fun classify(model: dynamic, context: dynamic, options: dynamic = undefined): Promise<dynamic> = startPromise {
        val signal = combine(options?.signal)
        runClassifyOperation(providers, model, context, requestOptions(options, signal), apiProviders) { target, overrides, requestSignal ->
            ensureOpen()
            lookupAuth(target, overrides, requestSignal)
        }
    }

    fun hasConfiguredAuth(providerId: String): Boolean {
        if (approved.containsKey(providerId)) return configured.contains(providerId)
        return provisionallyConfigured(providerId)
    }

    private fun provisionallyConfigured(providerId: String): Boolean {
        if (stored.containsKey(providerId) && providers[providerId] != null) return true
        if (providers[providerId]?.configured() == true) return true
        return providers[providerId] == null && virtuals.list(providerId).isNotEmpty()
    }

    fun checkAuth(providerId: String, options: dynamic = undefined): Promise<dynamic> = startPromise {
        ensureOpen()
        resolve(ready)
        val signal = combine(options?.signal)
        throwIfAborted(signal)
        val record = providers[providerId]
        if (record != null) record.check(signal, credentials.read(providerId, signal))
        else if (virtuals.list(providerId).isNotEmpty()) json("type" to "api_key", "source" to "virtual")
        else undefined
    }

    fun resolveModel(model: dynamic, messages: dynamic, options: dynamic): Promise<dynamic> = startPromise {
        ensureOpen()
        resolved(model, messages, options)
    }

    fun stream(model: dynamic, context: dynamic, options: dynamic = undefined): dynamic =
        openStream(model, context, options, allowAdHoc = true) { requested, selected, transcript, request ->
            val catalog = selected.model
            if (jsIsVirtualModel(catalog)) {
                error("Virtual model ${catalog.provider}/${catalog.id} must be routed before streaming")
            }
            dispatch(false, requested, catalog, transcript, request, selected.owner)
        }

    fun streamSimple(model: dynamic, context: dynamic, options: dynamic = undefined): dynamic =
        openStream(model, context, options, allowAdHoc = true) { requested, selected, transcript, request ->
            val catalog = selected.model
            if (!jsIsVirtualModel(catalog)) {
                return@openStream dispatch(true, requested, catalog, transcript, request, selected.owner)
            }
            val route = resolved(catalog, transcript.messages, json(
                "reason" to "direct",
                "thinkingLevel" to (request?.reasoning ?: "off"),
                "signal" to request?.signal,
            ))
            val routed = route.model
            val limit = (routed.maxTokens as? Number)?.toInt() ?: 0
            val maxTokens = (request?.maxTokens as? Number)?.toInt()
            val next = js("Object").assign(json(), request ?: json())
            if (maxTokens != null && limit > 0) next.maxTokens = minOf(maxTokens, limit)
            next.reasoning = if (route.thinkingLevel == "off") undefined else route.thinkingLevel
            if (routed.provider != catalog.provider) {
                js("delete next.apiKey; delete next.headers; delete next.env; delete next.authorization")
            }
            dispatch(true, requested, routed, transcript, next)
        }

    fun complete(model: dynamic, context: dynamic, options: dynamic = undefined): Promise<dynamic> =
        stream(model, context, options).result()

    fun completeSimple(model: dynamic, context: dynamic, options: dynamic = undefined): Promise<dynamic> =
        streamSimple(model, context, options).result()

    fun refresh(options: dynamic = undefined): Promise<dynamic> {
        joinRegistrationRefresh(options)?.let { return it }
        val tracking = options === registrationOptions
        if (tracking) registrationQueued = true
        val pending = startPromise {
            if (closed || lifetime.signal.aborted == true) {
                return@startPromise json("aborted" to true, "errors" to js("new Map()"))
            }
            resolve(ready)
            if (tracking) registrationQueued = false
            val signal = combine(options?.signal)
            val selected = selectedProviders(options?.providers)
            // Disk catalog reload is independent of caller cancellation, matching Pi.
            reloadCatalog(selected)
            if (closed || lifetime.signal.aborted == true) {
                return@startPromise json("aborted" to true, "errors" to js("new Map()"))
            }
            recomposeProviders(selected)
            if (tracking) registrationRefreshEpoch = registrationEpoch
            val records = providers.values.filter { selected == null || selected.contains(it.id) }
            val network = options?.allowNetwork == true
            // Delegate authorized refresh to installed providers. There is no ambient remote catalog.
            require(!network || records.isNotEmpty()) { "Network model refresh is not supported" }
            val errors = sync.refreshModels(records, network, signal, ::publishModels)
            rebuild()
            if (selected != null) {
                available = filteredAvailable(available)
                for (providerId in selected) {
                    try {
                        refreshProviderAvailability(providerId, signal)
                    } catch (error: Throwable) {
                        if (signal?.aborted != true) errors.set(providerId, error)
                    } catch (error: dynamic) {
                        if (signal?.aborted != true) errors.set(providerId, error)
                    }
                }
            } else {
                try {
                    refreshAllAvailability(signal)
                } catch (_: Throwable) {
                } catch (_: dynamic) {
                }
            }
            json("aborted" to (signal?.aborted == true), "errors" to errors)
        }
        if (tracking) trackRegistrationRefresh(pending)
        return pending
    }

    fun close(): Promise<dynamic> = dispose()

    fun settleCredentialWrites(): Promise<dynamic> = startPromise {
        credentials.settled()
        undefined
    }

    fun dispose(): Promise<dynamic> {
        closed = true
        catalogSeq += 1
        lifetime.abort()
        sync.abortRefreshes()
        registrationLeases.clear()
        return settleCredentialWrites()
    }

    fun login(providerId: String, type: dynamic = undefined, interaction: dynamic = undefined, options: dynamic = undefined): Promise<dynamic> {
        if (!credentials.enabled) return Promise.reject(Exception("Model runtime login is not supported"))
        ensureOpen()
        return sync.login(providerId, type, interaction ?: json(), options)
    }

    fun logout(providerId: String, options: dynamic = undefined): Promise<dynamic> {
        if (!credentials.enabled) return Promise.reject(Exception("Model runtime logout is not supported"))
        ensureOpen()
        return sync.logout(providerId, options)
    }

    fun setRuntimeApiKey(providerId: String, apiKey: String, options: dynamic = undefined): Promise<dynamic> =
        sync.setRuntimeApiKey(providerId, apiKey, options)

    fun removeRuntimeApiKey(providerId: String, options: dynamic = undefined): Promise<dynamic> =
        sync.removeRuntimeApiKey(providerId, options)

    fun isUsingOAuth(providerId: String): Boolean =
        hasConfiguredAuth(providerId) && (auth[providerId]?.type ?: stored[providerId]) == "oauth"

    fun isUsingSubscription(providerId: String): Boolean =
        isUsingOAuth(providerId) && providers[providerId]?.subscription() == true

    fun getError(): dynamic {
        val errors = mutableListOf<String>()
        catalogError?.let(errors::add)
        for ((providerId, error) in compositionErrors) errors.add("Provider \"$providerId\": $error")
        availability.error?.let { errors.add("Availability refresh: $it") }
        return if (errors.isEmpty()) undefined else errors.joinToString("\n\n")
    }

    fun getAuth(providerOrModel: dynamic, overrides: dynamic = undefined): Promise<dynamic> = startPromise {
        ensureOpen()
        resolve(ready)
        val signal = combine(overrides?.signal)
        throwIfAborted(signal)
        val result = lookupAuth(providerOrModel, overrides ?: json(), signal)
        throwIfAborted(signal)
        result
    }

    private suspend fun warmup(signal: dynamic) {
        rememberStored(signal)
        rebuild()
        try {
            refreshAllAvailability(signal)
        } catch (_: Throwable) {
        } catch (_: dynamic) {
        }
    }

    private suspend fun rememberStored(signal: dynamic) {
        stored.clear()
        if (!credentials.enabled) return
        val listed = credentials.list(signal)
        for (entry in listed) {
            val id = entry?.providerId as? String ?: continue
            stored[id] = entry.type as? String ?: continue
        }
    }

    private suspend fun synchronizeProvider(providerId: String, signal: dynamic) {
        rememberStored(signal)
        val record = providers[providerId]
        if (record != null) {
            val errors = sync.refreshModels(listOf(record), false, signal, ::publishModels)
            if (signal?.aborted == true) signal.throwIfAborted()
            val refreshError = errors.get(providerId)
            if (credPresent(refreshError)) credThrow(refreshError)
        }
        rebuild()
        refreshProviderAvailability(providerId, signal)
    }

    private fun publishModels(providerId: String, generation: Int, signal: dynamic, publication: dynamic): Promise<dynamic> =
        publications.publish(providerId, generation, signal, publication, { sync.refreshGeneration(providerId) }) {
            rebuild()
        }

    private suspend fun refreshAllAvailability(signal: dynamic) {
        val pass = availability.beginFull()
        try {
            val nextStored = listedStored(signal)
            val nextConfigured = linkedSetOf<String>()
            val nextAuth = linkedMapOf<String, dynamic>()
            val nextAvailable = mutableListOf<dynamic>()
            for (id in providerIds()) {
                credAbort(signal)
                val checked = inspect(id, signal, credentials.read(id, signal))
                if (checked != null) {
                    nextConfigured.add(id)
                    nextAuth[id] = checked.auth
                    nextAvailable.addAll(checked.models)
                }
            }
            credAbort(signal)
            // A newer pass owns the snapshot. Drop this result instead of writing it back.
            if (!availability.canCommitFull(pass)) return
            stored.clear()
            stored.putAll(nextStored)
            configured.clear()
            configured.addAll(nextConfigured)
            auth.clear()
            auth.putAll(nextAuth)
            approved.clear()
            for (id in providerIds()) approved[id] = linkedSetOf()
            for (model in nextAvailable) {
                val provider = model.provider as String
                approved.getOrPut(provider) { linkedSetOf() }.add(model.id as String)
            }
            available = nextAvailable.toTypedArray()
            availability.acceptSuccess(pass.errorSeq)
        } catch (error: Throwable) {
            availability.acceptFailure(pass.errorSeq, signal?.aborted == true, availabilityErrorText(error))
            throw error
        } catch (error: dynamic) {
            availability.acceptFailure(pass.errorSeq, signal?.aborted == true, availabilityErrorText(error))
            credThrow(error)
        }
    }

    private suspend fun refreshProviderAvailability(providerId: String, signal: dynamic) {
        // Invalidate any full availability pass that started before this credential change.
        val pass = availability.beginScoped(providerId)
        try {
            val credential = credentials.read(providerId, signal)
            val checked = inspect(providerId, signal, credential)
            credAbort(signal)
            if (!availability.canCommitScoped(pass)) return
            if (checked != null) {
                configured.add(providerId)
                auth[providerId] = checked.auth
            } else {
                configured.remove(providerId)
                auth.remove(providerId)
            }
            if (credPresent(credential)) stored[providerId] = credential.type as String
            else if (credentials.hasRuntimeApiKey(providerId)) stored[providerId] = "api_key"
            else stored.remove(providerId)
            val others = available.filter { it.provider != providerId }
            val next = mutableListOf<dynamic>()
            next.addAll(others)
            if (checked != null) next.addAll(checked.models)
            approved[providerId] = checked?.models?.map { it.id as String }?.toMutableSet() ?: linkedSetOf()
            available = filteredAvailable(next.toTypedArray())
            availability.acceptSuccess(pass.errorSeq)
        } catch (error: Throwable) {
            availability.acceptScopedFailure(pass, signal?.aborted == true, availabilityErrorText(error))
            throw error
        } catch (error: dynamic) {
            availability.acceptScopedFailure(pass, signal?.aborted == true, availabilityErrorText(error))
            credThrow(error)
        }
    }

    private suspend fun listedStored(signal: dynamic): Map<String, String> {
        val next = linkedMapOf<String, String>()
        if (!credentials.enabled) return next
        val listed = credentials.list(signal)
        for (entry in listed) {
            val id = entry?.providerId as? String ?: continue
            next[id] = entry.type as? String ?: continue
        }
        return next
    }

    private fun availabilityErrorText(error: dynamic): String {
        val message = error?.message
        return if (message is String && message != "") message else js("String")(error) as String
    }

    private suspend fun inspect(providerId: String, signal: dynamic, credential: dynamic): Availability? {
        val record = providers[providerId]
        if (record == null) {
            val virtual = virtuals.list(providerId)
            if (virtual.isEmpty()) return null
            return Availability(json("type" to "api_key", "source" to "virtual"), virtual)
        }
        val checked = record.check(signal, credential)
        if (checked == null && !record.configured()) return null
        val authCheck = checked ?: json("type" to "api_key", "source" to "registered")
        val models = record.filterAvailable(catalog[providerId]?.values?.toTypedArray() ?: emptyArray(), credential)
        val virtual = virtuals.list(providerId)
        val hidden = virtual.mapTo(mutableSetOf()) { it.id as String }
        return Availability(authCheck, (models.filter { it.id !in hidden } + virtual.toList()).toTypedArray())
    }

    private suspend fun resolved(model: dynamic, messages: dynamic, options: dynamic): dynamic {
        val route = virtuals.resolve(model, messages, options ?: json())
        val target = route?.model
        val name = "Virtual model ${model.provider}/${model.id}"
        val physical = physical(target.provider as String, target.id as String)
        require(physical != null) {
            "$name routed to ${target?.provider}/${target?.id}, which is not a physical model."
        }
        require(hasConfiguredAuth(physical.provider as String)) {
            "$name routed to ${physical.provider}/${physical.id}, which has no credentials."
        }
        route.model = copyModel(physical)
        return route
    }

    private suspend fun dispatch(
        simple: Boolean,
        requested: dynamic,
        model: dynamic,
        context: dynamic,
        options: dynamic,
        adHocOwner: dynamic = null,
    ): dynamic {
        val id = model.provider as String
        val provider = providers[id]
        require(provider != null) { "Unknown provider: ${model.provider}" }
        val resolution = resolve(getAuth(model, json(
            "apiKey" to (options?.apiKey ?: undefined),
            "env" to (options?.env ?: undefined),
            "signal" to options?.signal,
        )))
        val (resolvedTarget, request) = provider.applyResolved(model, options, resolution)
        val target = retainAuthorizedBaseUrl(requested, model, resolvedTarget, resolution, options)
        applySessionHeaders(target, request)
        val transform = options?.transformHeaders
        if (jsTypeOf(transform) == "function") {
            request.headers = resolve(transform.call(undefined, request.headers ?: json()))
        }
        js("delete request.transformHeaders")
        throwIfAborted(request.signal)
        if (adHocOwner != null) {
            // Never fall through to a generic transport or a replacement while awaiting auth.
            require(configs[id] === adHocOwner) { "Provider $id changed during dispatch" }
            return adHocOwner.streamSimple.call(isolateOverlayConfig(adHocOwner), target, context, request)
        }
        return provider.stream(simple, target, context, request)
    }

    private fun openStream(
        model: dynamic,
        context: dynamic,
        options: dynamic,
        allowAdHoc: Boolean,
        setup: suspend (dynamic, StreamTarget, dynamic, dynamic) -> dynamic,
    ): dynamic {
        val stream = eventStream()
        val signal = combine(options?.signal)
        startPromise {
            var catalog: dynamic = model
            try {
                ensureOpen()
                throwIfAborted(signal)
                val selected = lookup(model, allowAdHoc)
                catalog = selected.model
                val inner = setup(model, selected, transcript(context), requestOptions(options, signal))
                forward(inner, stream, signal)
            } catch (error: Throwable) {
                fail(stream, catalog, error, signal?.aborted == true)
            } catch (error: dynamic) {
                fail(stream, catalog, error, signal?.aborted == true)
            }
        }
        return stream
    }

    private suspend fun forward(inner: dynamic, outer: dynamic, signal: dynamic) {
        val source = resolveMaybeAbort(inner, signal)
        val iterator = source[js("Symbol.asyncIterator")]?.call(source)
        if (iterator != null) {
            while (true) {
                throwIfAborted(signal)
                val step = resolveMaybeAbort(iterator.next(), signal)
                if (step.done == true) break
                outer.push(step.value)
            }
        }
        val message = if (source?.result != null) resolveMaybeAbort(source.result(), signal) else undefined
        outer.end(message)
    }

    private fun fail(stream: dynamic, model: dynamic, error: dynamic, aborted: Boolean) {
        val message: dynamic = json(
            "role" to "assistant",
            "content" to emptyArray<String>(),
            "api" to (model?.api ?: "unknown"),
            "provider" to (model?.provider ?: "unknown"),
            "model" to (model?.id ?: "unknown"),
            "usage" to json(
                "input" to 0, "output" to 0, "cacheRead" to 0, "cacheWrite" to 0, "totalTokens" to 0,
                "cost" to json("input" to 0, "output" to 0, "cacheRead" to 0, "cacheWrite" to 0, "total" to 0),
            ),
            "stopReason" to if (aborted) "aborted" else "error",
            "errorMessage" to (error?.message ?: js("String")(error)),
            "timestamp" to Date.now(),
        )
        stream.push(json("type" to "error", "reason" to message.stopReason, "error" to message))
        stream.end(message)
    }

    private class StreamTarget(val model: dynamic, val owner: dynamic = null)

    private fun lookup(model: dynamic, allowAdHoc: Boolean): StreamTarget {
        val provider = model?.provider as? String
        val id = model?.id as? String
        require(!provider.isNullOrBlank() && !id.isNullOrBlank()) { "Expected a catalog model with provider and id" }
        requireChatOperation(model)
        val found = getModel(provider, id)
        if (found != null) return StreamTarget(found)
        if (hasTypedModel(providers, provider, id)) error("Model $provider/$id is not a chat model")

        // Only an explicit, API-matched extension owns an uncatalogued chat endpoint.
        val api = model.api as? String
        val owner = configs[provider]
        require(allowAdHoc && owner != null && providers[provider] != null &&
            !api.isNullOrBlank() && api == owner.api && !jsIsVirtualModel(model) &&
            jsTypeOf(owner.streamSimple) == "function" && owner.streamSimple !== transport
        ) { "Unknown model $provider/$id" }
        val copy = copyModel(model)
        js("delete copy.apiKey; delete copy.authorization")
        return StreamTarget(copy, owner)
    }

    private fun physical(provider: String, id: String): dynamic {
        if (virtuals.get(provider, id) != null) return null
        return catalog[provider]?.get(id)
    }

    private fun rebuild(changed: String? = null) {
        val candidate = providers.mapValues { (_, provider) ->
            provider.models().filter { it.type == null || it.type == "chat" }.associateBy { it.id as String }
        }
        val models = mutableListOf<dynamic>()
        val ids = linkedSetOf<String>()
        ids.addAll(providers.keys)
        for (model in virtuals.list(null)) ids.add(model.provider as String)
        for (id in ids) {
            val hidden = virtuals.list(id).map { it.id as String }.toSet()
            candidate[id]?.values?.filter { it.id !in hidden }?.let(models::addAll)
            models.addAll(virtuals.list(id))
        }
        val typed = listedOperationSnapshot()
        val provisional = ids.filter { it == changed || !approved.containsKey(it) }
            .filter(::provisionallyConfigured)
        if (changed != null) invalidateProvider(changed)
        catalog = candidate
        all = models.toTypedArray()
        operations = typed
        for (id in provisional) {
            configured.add(id)
            approved[id] = all.filter { it.provider == id }.map { it.id as String }.toMutableSet()
        }
        available = all.filter { model ->
            val provider = model.provider as String
            provider in configured && approved[provider]?.contains(model.id as String) == true
        }.toTypedArray()
    }

    private fun filteredAvailable(source: Array<dynamic>): Array<dynamic> {
        val current = all.associateBy { (it.provider as String) + "/" + (it.id as String) }
        val kept = mutableListOf<dynamic>()
        val seen = linkedSetOf<String>()
        for (model in source) {
            val key = (model.provider as String) + "/" + (model.id as String)
            val live = current[key] ?: continue
            if (!hasConfiguredAuth(model.provider as String) && providers[model.provider as String] != null) continue
            if (seen.add(key)) kept.add(live)
        }
        return kept.toTypedArray()
    }

    private fun transcript(context: dynamic): dynamic {
        if (context == null) return json("messages" to emptyArray<dynamic>())
        if (js("Array").isArray(context) == true) return json("messages" to context)
        val messages = context.messages ?: emptyArray<dynamic>()
        if (context.systemPrompt == null && context.tools == null) return json("messages" to messages)
        val lead: dynamic = json(
            "role" to "system",
            "content" to (context.systemPrompt ?: ""),
            "timestamp" to 0,
        )
        if (context.tools != null) lead.toolsAdded = context.tools
        val combined = js("Array").of(lead)
        js("combined.push.apply(combined, messages)")
        return json("messages" to combined)
    }

    private fun requestOptions(options: dynamic, signal: dynamic): dynamic {
        val request = js("Object").assign(json(), options ?: json())
        request.signal = signal
        return request
    }

    private fun combine(signal: dynamic): dynamic {
        val local = lifetime.signal
        if (signal == null || jsTypeOf(signal) == "undefined") return local
        val any = js("AbortSignal").any
        return if (jsTypeOf(any) == "function") any.call(js("AbortSignal"), js("Array").of(signal, local)) else signal
    }

    private fun eventStream(): dynamic {
        val stream: dynamic = JsEventStream(
            { event: dynamic -> event.type == "done" || event.type == "error" },
            { event: dynamic -> if (event.type == "done") event.message else event.error },
            timed = true,
            explicitEnd = true,
        )
        stream[js("Symbol.asyncIterator")] = { stream }
        return stream
    }

    private fun ensureOpen() {
        check(!closed) { "Model runtime is closed" }
    }

    private suspend fun lookupAuth(providerOrModel: dynamic, overrides: dynamic, signal: dynamic): dynamic {
        val named = jsTypeOf(providerOrModel) == "string"
        val providerId = if (named) providerOrModel as String else providerOrModel?.provider as? String
        if (providerId.isNullOrBlank()) return undefined
        val modelId = if (named) null else providerOrModel?.id as? String
        val typed = if (named) "chat" else operationType(providerOrModel)
        val catalog = when {
            modelId.isNullOrBlank() -> null
            typed != "chat" -> findOperationModel(providers, typed, providerId, modelId)
            else -> physical(providerId, modelId) ?: getModel(providerId, modelId)
        }
        val record = providers[providerId]
        if (record != null) {
            val storedCredential = credentials.read(providerId, signal)
            val headerModel = catalog ?: if (named) undefined else providerOrModel
            val resolved = record.resolveAuth(
                providerOrModel, headerModel, overrides, signal, storedCredential, credentials,
            )
            return mergeConfiguredModelHeaders(named, catalog ?: providerOrModel, resolved, overrides)
        }
        if (virtuals.list(providerId).isNotEmpty()) return json("auth" to json(), "source" to "virtual")
        return undefined
    }

    private fun mergeConfiguredModelHeaders(
        named: Boolean,
        model: dynamic,
        resolution: dynamic,
        overrides: dynamic,
    ): dynamic {
        if (named || resolution == null || jsTypeOf(resolution) == "undefined") return resolution
        val env: dynamic = js("Object").assign(json(), resolution.env ?: json(), overrides?.env ?: json())
        val configured = configuredModelHeaders(model, env)
        if (configured == null) return resolution
        val copy = copyAuth(resolution)
        copy.auth.headers = mergeHeaders(copy.auth?.headers, configured)
        return copy
    }

    private fun configuredModelHeaders(model: dynamic, env: dynamic): dynamic {
        val providerId = model.provider as? String ?: return null
        val type = operationType(model)
        val catalogHeaders = lastModelHeaders(catalogs[providerId]?.models, type, model?.id)
        val extensionHeaders = lastModelHeaders(configs[providerId]?.models, type, model?.id)
        val table = when (type) {
            "image" -> catalogs[providerId]?.imageModelOverrides
            "classifier" -> catalogs[providerId]?.classifierModelOverrides
            else -> catalogs[providerId]?.modelOverrides
        }
        val overrideHeaders = if (table == null || model?.id == null) null else table[model.id]?.headers
        val raw = mergeHeaders(mergeHeaders(catalogHeaders, extensionHeaders), overrideHeaders)
        return configValues.resolveHeadersOrThrow(raw, "model \"$providerId/${model.id}\"", env)
    }

    private fun lastModelHeaders(models: dynamic, type: String, id: dynamic): dynamic {
        if (models == null || jsTypeOf(models) == "undefined" || js("Array").isArray(models) != true) return null
        val listed: Array<dynamic> = models.unsafeCast<Array<dynamic>>()
        var headers: dynamic = null
        for (entry in listed) {
            if (operationType(entry) == type && entry?.id == id && entry?.headers != null) headers = entry.headers
        }
        return headers
    }

    // Catalog lookup drops caller baseUrl. Keep a previously authorized URL only when it
    // still matches the credential-owned resolution, matching Pi request routing.
    private suspend fun retainAuthorizedBaseUrl(
        requested: dynamic,
        catalog: dynamic,
        target: dynamic,
        resolution: dynamic,
        options: dynamic,
    ): dynamic {
        if (resolution?.auth?.baseUrl != null) return target
        val requestedUrl = requested?.baseUrl as? String ?: return target
        val catalogUrl = catalog?.baseUrl as? String
        if (requestedUrl.isEmpty() || requestedUrl == catalogUrl) return target
        val owned = lookupAuth(catalog, json(
            "env" to (options?.env ?: undefined),
            "signal" to options?.signal,
        ), options?.signal)
        val ownedUrl = owned?.auth?.baseUrl as? String ?: return target
        if (requestedUrl != ownedUrl) return target
        return js("Object").assign(json(), target, json("baseUrl" to ownedUrl))
    }

    private fun throwIfAborted(signal: dynamic) {
        if (signal?.aborted == true) signal.throwIfAborted()
    }

    private fun applySessionHeaders(model: dynamic, request: dynamic) {
        val sessionId = request?.sessionId as? String ?: return
        val provider = model.provider as? String ?: return
        val baseUrl = model.baseUrl as? String ?: ""
        val extra = getOpenCodeSessionHeaders(ClientIdentityTarget(provider, baseUrl), sessionId) ?: return
        val headers = json()
        for ((name, value) in extra) headers[name] = value
        request.headers = mergeHeaders(headers, request.headers)
    }

    private fun streamingConfig(config: dynamic): dynamic {
        if (config == null) return config
        val copy = isolateOverlayConfig(config)
        if (js("Array").isArray(copy.models) != true && jsTypeOf(copy.refreshModels) != "function") {
            copy.models = emptyArray<dynamic>()
        }
        // Keep the global chat transport off the stored registration so it cannot declare API types.
        if (copy.stream == null && copy.streamSimple == null && jsTypeOf(transport) == "function" &&
            !nonChatProviderApi(copy.api as? String)
        ) {
            copy.streamSimple = transport
        }
        return copy
    }

    private fun nonChatProviderApi(api: String?): Boolean {
        if (api.isNullOrBlank()) return false
        if (lookupHostApiProvider(apiProviders, "classifier", api) != null) return true
        if (lookupHostApiProvider(apiProviders, "image", api) != null) return true
        val known = collectKnownApis(natives.values)
        fun listed(values: dynamic): Boolean =
            values != null && js("Array").isArray(values) == true &&
                values.unsafeCast<Array<dynamic>>().any { it == api }
        return listed(known.classifier) || listed(known.image)
    }

    private fun providerIds(): List<String> {
        val ids = linkedSetOf<String>()
        ids.addAll(providers.keys)
        for (model in virtuals.list(null)) ids.add(model.provider as String)
        return ids.toList()
    }

    private fun selectedProviders(value: dynamic): Set<String>? {
        if (value == null || jsTypeOf(value) == "undefined") return null
        val ids = linkedSetOf<String>()
        val items: Array<dynamic> = value.unsafeCast<Array<dynamic>>()
        for (item in items) (item as? String)?.let(ids::add)
        return ids
    }

    private class Availability(val auth: dynamic, val models: Array<dynamic>)

    private fun bindProvider(id: String, strict: Boolean = true) {
        val native = natives[id]
        val catalog = catalogs[id]
        val config = configs[id]
        if (native == null && catalog == null && config == null) {
            providers.remove(id)
            compositionErrors.remove(id)
            return
        }
        try {
            val overlay = overlayOf(id, native, catalog, config)
            overlay.models()
            val composed = overlay.composed()
            providers[id] = when {
                native == null && catalog == null ->
                    JsRuntimeProvider(id, native = null, config = streamingConfig(config), configValues = configValues)
                catalog == null && config == null && composed === native ->
                    JsRuntimeProvider(id, native = native, config = null, configValues = configValues)
                else -> JsRuntimeProvider(id, native = composed, config = null, configValues = configValues)
            }
            compositionErrors.remove(id)
        } catch (error: Throwable) {
            if (strict) throw error
            rememberComposition(id, native, error.message ?: error.toString())
        } catch (error: dynamic) {
            if (strict) throw error
            rememberComposition(id, native, js("String")(error?.message ?: error) as String)
        }
    }

    private fun rememberComposition(id: String, native: dynamic, message: String) {
        compositionErrors[id] = message
        if (native != null) providers[id] = JsRuntimeProvider(id, native = native, config = null, configValues = configValues)
        else providers.remove(id)
    }

    private fun overlayOf(id: String, native: dynamic, catalog: dynamic, config: dynamic): JsProviderOverlay =
        JsProviderOverlay(id, native, catalog, config, transport, collectKnownApis(natives.values), apiProviders, configValues)

    private fun rebindCatalogs(except: String) {
        for (id in catalogs.keys) if (id != except) bindProvider(id, strict = false)
    }

    private fun listedOperationSnapshot(): Array<dynamic> =
        operationModels(providers, "image", null).toList().let { images ->
            (images + operationModels(providers, "classifier", null).toList()).toTypedArray()
        }

    // Building a catalog can execute host getters. A failed candidate must leave
    // the original stream callbacks, catalog and availability snapshot in sync.
    private fun replaceProvider(id: String, native: dynamic, config: dynamic, strict: Boolean) {
        val previousNative = natives[id]
        val previousConfig = configs[id]
        val previousProviders = providers.toMap()
        val previousErrors = compositionErrors.toMap()
        val previousCatalog = catalog
        val previousAll = all
        val previousOperations = operations
        val previousAvailable = available
        val previousConfigured = configured.toSet()
        val previousAuth = auth.toMap()
        val previousApproved = approved.mapValues { (_, ids) -> ids.toMutableSet() }
        val previousProviderSeq = availability.providerGenerations()
        fun applyLayers(base: dynamic, overlay: dynamic) {
            if (base == null) natives.remove(id) else natives[id] = base
            if (overlay == null) configs.remove(id) else configs[id] = overlay
        }
        var committed = false
        try {
            applyLayers(native, config)
            bindProvider(id, strict)
            rebindCatalogs(id)
            rebuild(changed = id)
            committed = true
        } finally {
            if (!committed) {
                applyLayers(previousNative, previousConfig)
                providers.clear()
                providers.putAll(previousProviders)
                compositionErrors.clear()
                compositionErrors.putAll(previousErrors)
                catalog = previousCatalog
                all = previousAll
                operations = previousOperations
                available = previousAvailable
                configured.clear()
                configured.addAll(previousConfigured)
                auth.clear()
                auth.putAll(previousAuth)
                approved.clear()
                approved.putAll(previousApproved)
                availability.restoreProviderGenerations(previousProviderSeq)
            }
        }
        if (committed) refreshAfterRegistration()
    }

    // Use the public hook so an embedding host can coordinate catalog refresh on registration.
    private fun refreshAfterRegistration() {
        if (closed || lifetime.signal.aborted == true) return
        registrationEpoch += 1
        this.asDynamic().refresh(registrationOptions)
    }

    private fun joinRegistrationRefresh(options: dynamic): Promise<dynamic>? {
        val inFlight = registrationRefreshInFlight ?: return null
        // Registrations made in the same synchronous burst share one pass. Once a
        // pass has started, an explicit request must be able to supersede it.
        if (!registrationQueued && options !== registrationOptions) return null
        if (options?.allowNetwork == true) return null
        if (options?.signal != null && jsTypeOf(options.signal) != "undefined") return null
        return inFlight
    }

    private fun trackRegistrationRefresh(pending: Promise<dynamic>) {
        registrationRefreshInFlight = pending
        pending.then<dynamic>({
            finishRegistrationRefresh(pending)
            undefined
        }, {
            finishRegistrationRefresh(pending)
            undefined
        })
    }

    private fun finishRegistrationRefresh(pending: Promise<dynamic>) {
        if (registrationRefreshInFlight !== pending) return
        registrationRefreshInFlight = null
        if (!closed && registrationEpoch != registrationRefreshEpoch) refreshAfterRegistration()
    }

    private fun recomposeProviders(selected: Set<String>?) {
        if (selected != null) {
            for (id in selected) bindProvider(id, strict = false)
            return
        }
        val ids = linkedSetOf<String>()
        ids.addAll(providers.keys)
        ids.addAll(catalogs.keys)
        ids.addAll(natives.keys)
        ids.addAll(configs.keys)
        for (id in ids) bindProvider(id, strict = false)
    }

    private fun catalogFromOptions(opts: dynamic): JsModelConfig {
        if (!missing(opts, "modelsConfig")) return JsModelConfig.fromDynamic(opts.modelsConfig)
        val modelsPath = opts.modelsPath
        if (modelsPath == null || jsTypeOf(modelsPath) == "undefined") return JsModelConfig.empty()
        error("Model catalog path requires ModelRuntime.create")
    }

    private suspend fun reloadCatalog(selected: Set<String>?) {
        val loader = catalogLoader
        if (loader == null || jsTypeOf(loader) != "function") return
        val seq = ++catalogSeq
        val loaded = resolve(loader())
        if (closed || seq != catalogSeq) return
        applyCatalog(JsModelConfig.fromDynamic(loaded), selected)
    }

    private fun applyCatalog(loaded: JsModelConfig, selected: Set<String>?) {
        val previous = catalogs.keys.toList()
        catalogError = catalogErrorText(loaded.getError())
        catalogs.clear()
        for (id in loaded.getProviderIds()) catalogs[id] = loaded.getProvider(id)
        val ids = linkedSetOf<String>()
        if (selected != null) {
            ids.addAll(selected)
        } else {
            ids.addAll(previous)
            ids.addAll(catalogs.keys)
            ids.addAll(natives.keys)
            ids.addAll(configs.keys)
        }
        for (id in ids) bindProvider(id, strict = false)
        rebuild()
    }

    private suspend fun prepareDeferred(requested: dynamic, catalog: dynamic, options: dynamic): DeferredCall {
        ensureOpen()
        val signal = combine(options?.signal)
        throwIfAborted(signal)
        val record = providers[catalog.provider as String]
        require(record != null) { "Unknown provider: ${catalog.provider}" }
        val composed = getProvider(catalog.provider as String)
        val resolution = lookupAuth(catalog, json(
            "apiKey" to options?.apiKey,
            "env" to options?.env,
            "signal" to signal,
        ), signal)
        val (resolvedTarget, request) = record.applyResolved(catalog, options, resolution)
        val target = retainAuthorizedBaseUrl(requested, catalog, resolvedTarget, resolution, request)
        applySessionHeaders(target, request)
        val transform = request.transformHeaders
        if (transform != null && jsTypeOf(transform) == "function") {
            request.headers = resolve(transform.call(options, request.headers ?: json()))
        }
        js("delete request.transformHeaders")
        throwIfAborted(signal)
        return DeferredCall(composed, target, request)
    }

}

private fun catalogErrorText(value: dynamic): String? {
    if (value == null || jsTypeOf(value) == "undefined") return null
    return value as? String
}

private class DeferredCall(val provider: dynamic, val model: dynamic, val options: dynamic)

private fun isolateOverlayConfig(config: dynamic): dynamic {
    val copy = isolateConfig(config)
    for (name in listOf("modelOverrides", "imageModelOverrides", "classifierModelOverrides")) {
        val table = copy[name] ?: continue
        val isolated = json()
        val keys: Array<String> = js("Object").keys(table)
        for (key in keys) isolated[key] = js("Object").assign(json(), table[key])
        copy[name] = isolated
    }
    return copy
}
