package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.startPromise
import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.RetryEvent
import cc.unitmesh.autodev.coding.compaction.jsEstimateProjectedContextTokens
import cc.unitmesh.autodev.coding.compaction.settings
import cc.unitmesh.autodev.coding.compaction.shouldCompact
import kotlin.js.json
import kotlinx.coroutines.CancellationException

/** Per-request virtual routing. The live selection stays on the session; only the request uses the physical model. */
internal class JsSessionRouting(private val owner: JsAgentSession) {
    private val prior: dynamic = owner.agent.options.prepareRequest
    private var summary: dynamic = null
    private val binding: (dynamic, dynamic) -> dynamic = { request, signal ->
        startPromise { prepare(request, signal) }
    }
    private var failed: dynamic = null
    private var lastAssistant: dynamic = null

    private fun present(value: dynamic) = value != null && value !== undefined

    val virtualSelection: Boolean get() = present(owner.model) && jsIsVirtualModel(owner.model)

    /** Physical model and thinking level of the latest successful response under a virtual selection. */
    val routedModel: dynamic
        get() {
            if (!virtualSelection) return undefined
            val latest = jsFindLatestResponse(owner.agent.state.messages)
            if (!present(latest)) return undefined
            val physical = physical(latest.provider as? String, latest.model as? String) ?: return undefined
            return json("model" to physical, "thinkingLevel" to (latest.thinkingLevel ?: undefined))
        }

    val limitsModel: dynamic get() = routedModel?.model ?: owner.model

    val limitsWindow: Int? get() = (limitsModel?.contextWindow as? Number)?.toInt()

    fun bind() { owner.agent.options.prepareRequest = binding }

    fun close() {
        if (owner.agent.options.prepareRequest === binding) owner.agent.options.prepareRequest = prior
        summary = null
    }

    /** Drop a cached summary route so the next summarizer resolves against the live branch. */
    fun resetSummaryRoute() {
        summary = null
    }

    fun beginRun() {
        failed = null
    }

    fun remember(message: Message) {
        if (message.role == "assistant") lastAssistant = owner.agent.values.export(message)
    }

    fun onRetry(event: RetryEvent) {
        if (event is RetryEvent.Scheduled) failed = lastAssistant
    }

    fun onCompaction(event: CompactionEvent) {
        summary = null
        if (event is CompactionEvent.End && event.willRetry) failed = lastAssistant
    }

    // Summarizing a split turn may issue two calls. Resolve the route once, after extension vetoes.
    suspend fun summaryRoute(selected: dynamic, level: String): dynamic {
        if (!jsIsVirtualModel(selected)) return null
        if (summary == null) {
            val runtime = owner.modelRuntime
            check(runtime?.resolveModel != null) { "Virtual model routing requires ModelRuntime.resolveModel" }
            val messages = jsConvertToLlm(owner.agent.state.messages)
            summary = runtime.resolveModel(selected, messages, json(
                "reason" to "direct", "thinkingLevel" to level, "signal" to owner.agent.signal
            ))
        }
        val route = resolve(summary)
        if (owner.agent.signal?.aborted == true) throw CancellationException("Summarization aborted")
        return route
    }

    private suspend fun prepare(request: dynamic, signal: dynamic): dynamic {
        val retry = failed
        failed = null
        var projection: dynamic = undefined
        suspend fun project(): dynamic {
            projection = owner.sessionManager.buildSessionProjection()
            val context = js("Object").assign(json(), request.context, json(
                "messages" to projection.messages, "tools" to owner.agent.state.tools.slice()
            ))
            val current = js("Object").assign(json(), request, json(
                "context" to context, "model" to (owner.model ?: request.model), "thinkingLevel" to owner.thinkingLevel
            ))
            val previous = if (prior != null) resolve(prior(current, signal)) else null
            return js("Object").assign(json(), current, previous ?: json())
        }
        var update = project()
        val selected = update.model
        if (!jsIsVirtualModel(selected)) return update
        val messages = update.context.messages.unsafeCast<Array<dynamic>>()
        val last = messages.indexOfLast { it.role == "assistant" }
        val userTurn = (last + 1 until messages.size).any { messages[it].role == "user" }
        val state = jsGetVirtualModelState(owner.sessionManager.getBranch(), selected.provider, selected.id)
        val options = json(
            "reason" to if (present(retry)) "retry" else if (userTurn) "user" else "continuation",
            "thinkingLevel" to update.thinkingLevel, "signal" to signal,
            "failed" to if (present(retry)) retry else undefined, "state" to state
        )
        val runtime = owner.modelRuntime
        check(runtime?.resolveModel != null) { "Virtual model routing requires ModelRuntime.resolveModel" }
        val route = resolve(runtime.resolveModel(selected, jsConvertToLlm(messages), options))
        if (signal?.aborted == true) error("Request aborted")
        if (route.state !== undefined && route.state !== state) storeState(selected, route)
        if (exceeds(route.model, projection)) {
            val abort = AbortSignal { signal?.aborted == true }
            owner.session.recovery.compact(CompactionReason.THRESHOLD, false, abort)
            update = project()
        }
        update.model = route.model
        update.thinkingLevel = route.thinkingLevel
        return update
    }

    private suspend fun storeState(model: dynamic, route: dynamic) {
        val id = owner.sessionManager.appendCustomEntry(
            VIRTUAL_MODEL_STATE_ENTRY, json("provider" to model.provider, "modelId" to model.id, "state" to route.state)
        )
        val entry = owner.sessionManager.getEntry(id)
        if (entry != null) owner.emit(json("type" to "entry_appended", "entry" to entry))
    }

    private fun exceeds(model: dynamic, projection: dynamic): Boolean {
        val window = (model?.contextWindow as? Number)?.toInt() ?: 0
        if (window <= 0) return false
        val config = owner.compactionSettings()
        if (!present(config)) return false
        val tokens = (jsEstimateProjectedContextTokens(projection, owner.sessionManager.getBranch()).tokens as Number).toInt()
        return shouldCompact(tokens, window, settings(config))
    }

    private fun physical(provider: String?, modelId: String?): dynamic {
        if (provider == null || modelId == null) return null
        val runtime = owner.modelRuntime ?: return null
        val found = when {
            runtime.getPhysicalModel != null -> runtime.getPhysicalModel(provider, modelId)
            runtime.getModel != null -> runtime.getModel(provider, modelId)
            else -> null
        }
        return if (found == null || jsIsVirtualModel(found)) null else found
    }

}
