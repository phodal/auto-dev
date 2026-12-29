package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import kotlin.js.json

/** Assemble per-request options after model selection. The host supplies transport, registry and identity. */
internal class JsSessionProvider(private val session: JsAgentSession, options: dynamic) {
    private val source = session.agent.options.streamFunction
    private val useExtensionStream = options.modelRuntime == null && options.customStream != true
    private val identity = js("Object").assign(json("client" to "autodev3", "userAgent" to "detailed"),
        options.clientIdentity ?: options.identity)
    private var closed = false
    private val resources: dynamic = js("new Map()")
    private val cache = if (session.modelRuntime?.streamSimple == null || options.customStream == true) null
    else JsCacheWarmer(session.modelRuntime, session.sessionManager, {
        val settings = session.settingsManager
        // A default transport must not cause extra model requests without an explicit host setting.
        val mode = options.cacheWarming ?: when {
            settings?.getGlobalSettings != null -> settings.getGlobalSettings().cacheWarming
            settings?.getCacheWarmingMode != null -> settings.getCacheWarmingMode()
            else -> null
        }
        if (mode == "idle" || mode == "streaming") mode as String else "off"
    }, { event: dynamic ->
        startPromise {
            val runner = session.extensionRunner
            if (runner?.hasHandlers == null || runner.hasHandlers(event.type) != true) event.action
            else resolve(runner.emit(event))?.action ?: event.action
        }
    }).also { warmer ->
        warmer.onWarmed = { entry: dynamic ->
            startPromise { session.emit(json("type" to "entry_appended", "entry" to entry)) }
        }
    }

    val cacheStatus: dynamic get() = cache?.status ?: undefined
    fun onAgentSettled() { cache?.onAgentSettled() }

    fun stream(model: dynamic, context: dynamic, request: dynamic): dynamic {
        check(!closed) { "Session has been disposed" }
        val settings = session.settingsManager
        val retry = if (settings?.getProviderRetrySettings != null) settings.getProviderRetrySettings() else null
        val params = js("Object").assign(json(), request)
        params.identity = identity
        val timeout = if (settings?.getHttpIdleTimeoutMs != null) settings.getHttpIdleTimeoutMs() else undefined
        params.timeoutMs = request?.timeoutMs ?: retry?.timeoutMs ?: if (timeout == 0) Int.MAX_VALUE else timeout
        if (params.websocketConnectTimeoutMs == null && settings?.getWebSocketConnectTimeoutMs != null) {
            params.websocketConnectTimeoutMs = settings.getWebSocketConnectTimeoutMs()
        }
        if (params.maxRetries == null) params.maxRetries = retry?.maxRetries
        if (params.maxRetryDelayMs == null) params.maxRetryDelayMs = retry?.maxRetryDelayMs
        val runner = session.extensionRunner
        if (runner?.hasHandlers != null) attachHooks(runner, params, request)
        params[js("Symbol.for(\"autodev3.sessionResources\")")] = resources
        if (cache != null && request?.sessionId == session.sessionId) {
            val prefix: Array<dynamic> = session.agent.state.messages.slice()
            cache.start(json("model" to model, "context" to context, "options" to params)) {
                val current: Array<dynamic> = session.agent.state.messages
                session.model?.provider == model.provider && session.model?.id == model.id &&
                    session.model?.baseUrl == model.baseUrl && current.size >= prefix.size &&
                    prefix.indices.all { current[it] === prefix[it] }
            }
        }
        if (useExtensionStream) {
            val local = session.extensionModels
            if (local != null && local.getPhysicalModel(model.provider, model.id) != null) {
                return local.streamSimple(model, context, params)
            }
        }
        return source(model, context, params)
    }

    private fun attachHooks(runner: dynamic, params: dynamic, request: dynamic) {
        if (runner.hasHandlers("before_provider_headers") == true) params.transformHeaders = { headers: dynamic ->
            startPromise {
                val merged = if (request?.transformHeaders == null) headers else resolve(request.transformHeaders(headers))
                resolve(runner.emit(json("type" to "before_provider_headers", "headers" to merged)))
                merged
            }
        }
        if (runner.hasHandlers("before_provider_request") == true) params.onPayload = { payload: dynamic, model: dynamic ->
            startPromise {
                val body = if (request?.onPayload == null) payload else resolve(request.onPayload(payload, model)) ?: payload
                val updated = resolve(runner.emit(json("type" to "before_provider_request", "payload" to body)))
                updated ?: body
            }
        }
        if (runner.hasHandlers("after_provider_response") == true) params.onResponse = { response: dynamic, model: dynamic ->
            startPromise {
                if (request?.onResponse != null) resolve(request.onResponse(response, model))
                resolve(runner.emit(json("type" to "after_provider_response", "status" to response.status,
                    "headers" to response.headers)))
            }
        }
        if (runner.hasHandlers("provider_stream_event") == true) params.onProviderStreamEvent = { data: dynamic, model: dynamic ->
            startPromise {
                if (request?.onProviderStreamEvent != null) resolve(request.onProviderStreamEvent(data, model))
                resolve(runner.emit(json("type" to "provider_stream_event", "data" to data,
                    "api" to model.api, "provider" to model.provider, "model" to model.id)))
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        cache?.cancel()
        resources.closed = true
        val entries: Array<dynamic> = js("Array").from(resources.values())
        resources.clear()
        for (entry in entries) entry.dispose()
    }
}
