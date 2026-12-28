package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.JsAgent
import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.ai.estimate.availableThinkingLevels
import cc.unitmesh.autodev.ai.estimate.effectiveLevel
import cc.unitmesh.autodev.coding.models.*
import kotlin.js.json

private fun modelKey(model: dynamic) = ModelKey(model.provider, model.id, model.type as? String ?: "chat")

internal class JsModelSelection(
    private val options: dynamic,
    private val session: AgentSession,
    private val localModels: () -> JsModelRuntime?,
    private val levelChanged: (String, String) -> Unit,
    private val notify: suspend (dynamic) -> Unit
) {
    private val agent: JsAgent = options.agent
    private val state get() = agent.state
    private val settings: dynamic = options.settingsManager
    private val runtime: dynamic = options.modelRuntime
    private var scoped: Array<dynamic> = options.scopedModels ?: js("[]")
    val scopedModels: Array<dynamic> get() = scoped.copyOf()

    fun setScopedModels(models: dynamic) {
        scoped = models ?: js("[]")
    }

    private suspend fun checkAuth(model: dynamic) {
        if (runtime?.checkAuth == null) return
        val auth = resolve(runtime.checkAuth(model.provider))
        check(js("Boolean")(auth) as Boolean) { "No API key for ${model.provider}/${model.id}" }
    }

    suspend fun checkPromptAuth() {
        val model = state.model
        check(model != null) { "No model selected." }
        if (runtime?.hasConfiguredAuth != null && runtime.hasConfiguredAuth(model.provider) == true) return
        if (runtime?.checkAuth == null) return
        val auth = resolve(runtime.checkAuth(model.provider))
        check(auth != null) { "No API key found for ${model.provider}." }
    }

    suspend fun setModel(next: dynamic, options: dynamic = undefined) {
        checkAuth(next)
        select(next, "set", persist = options?.persist == true)
    }

    private suspend fun select(next: dynamic, source: String, explicit: String? = null, persist: Boolean = false) {
        val previous = state.model
        val model = agent.values.model(next)
        val perModel = if (explicit == null && settings?.getModelThinkingLevel != null) {
            settings.getModelThinkingLevel(model.provider, model.id) as? String
        } else null
        val defaultLevel = if (explicit == null && perModel == null && settings?.getDefaultThinkingLevel != null) {
            settings.getDefaultThinkingLevel() as? String
        } else null
        val level = thinkingLevelForSwitch(model, state.thinkingLevel, explicit, perModel, defaultLevel)
        val previousLevel = state.thinkingLevel
        session.setModel(model, level)
        state.model = next
        state.thinkingLevel = level
        if (persist) persistModel(next)
        if (previousLevel != level) levelChanged(previousLevel, level)
        if (previous == null || modelKey(previous) != modelKey(next)) {
            notify(json("type" to "model_select", "model" to publicModel(next), "previousModel" to publicModel(previous), "source" to source))
        }
    }

    private fun persistModel(model: dynamic) {
        if (settings?.setDefaultModelAndProvider != null) settings.setDefaultModelAndProvider(model.provider, model.id)
        val key = modelKey(model)
        if (scoped.isEmpty() || scoped.any { modelKey(it.model) == key }) return
        scoped = scoped + json("model" to model)
        if (settings?.getEnabledModels == null || settings.setEnabledModels == null) return
        val enabled: Array<String> = settings.getEnabledModels() ?: return
        val reference = "${key.provider}/${key.id}"
        if (enabled.isNotEmpty() && enabled.none { it.equals(reference, ignoreCase = true) }) {
            settings.setEnabledModels(enabled + reference)
        }
    }

    suspend fun cycleModel(direction: String = "forward"): dynamic {
        val snapshot: Array<dynamic>? = if (runtime?.getAvailableSnapshot != null) runtime.getAvailableSnapshot()
            else localModels()?.getAvailableSnapshot()
        val isScoped = scoped.isNotEmpty()
        val models = if (isScoped) scoped else snapshot ?: return undefined
        val candidates = models.map { modelKey(if (isScoped) it.model else it) }
        val available = if (isScoped) snapshot?.map(::modelKey) else null
        val current = if (state.model == null) null else modelKey(state.model)
        val index = nextModelIndex(current, candidates, direction == "backward", available) ?: return undefined
        val entry = models[index]
        val next = if (isScoped) entry.model else entry
        val explicit = if (isScoped) entry.thinkingLevel as? String else null
        if (snapshot == null) checkAuth(next)
        select(next, "cycle", explicit)
        return json("model" to next, "thinkingLevel" to state.thinkingLevel, "isScoped" to isScoped)
    }

    // Host code can update the selected model's capabilities in place.
    private fun liveModel() = agent.values.model(state.model)

    fun getAvailableThinkingLevels(): Array<String> = availableThinkingLevels(liveModel()).toTypedArray()

    fun setThinkingLevel(level: String, options: dynamic = undefined) {
        applyLevel(effectiveLevel(liveModel(), level))
        if (options?.persist == true && settings?.setDefaultThinkingLevel != null) settings.setDefaultThinkingLevel(level)
    }

    private fun applyLevel(effective: String) {
        val previous = state.thinkingLevel
        if (previous == effective) return
        session.setModel(session.state.model, effective)
        state.thinkingLevel = effective
        levelChanged(previous, effective)
    }

    fun cycleThinkingLevel(): dynamic {
        val next = nextThinkingLevel(liveModel(), state.thinkingLevel) ?: return undefined
        applyLevel(next)
        return next
    }
}
