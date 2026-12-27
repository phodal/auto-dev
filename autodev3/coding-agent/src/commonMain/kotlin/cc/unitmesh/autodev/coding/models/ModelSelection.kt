package cc.unitmesh.autodev.coding.models

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.estimate.availableThinkingLevels
import cc.unitmesh.autodev.ai.estimate.effectiveLevel
import kotlinx.serialization.json.JsonPrimitive

data class ModelKey(val provider: String, val id: String, val type: String = "chat")

/** Return an index into the original list so scoped preferences stay attached to their models. */
fun nextModelIndex(
    current: ModelKey?,
    candidates: List<ModelKey>,
    backward: Boolean = false,
    available: List<ModelKey>? = null
): Int? {
    val enabled = available?.map { it.provider to it.id }?.toSet()
    val indices = candidates.indices.filter { i ->
        enabled == null || (candidates[i].provider to candidates[i].id) in enabled
    }
    val position = indices.indexOfFirst { candidates[it] == current }
    if (position < 0) return if (backward) indices.lastOrNull() else indices.firstOrNull()
    if (indices.size == 1) return null
    val step = if (backward) -1 else 1
    return indices[(position + step + indices.size) % indices.size]
}

fun thinkingLevelForSwitch(
    model: Model,
    current: String?,
    scoped: String? = null,
    perModel: String? = null,
    defaultLevel: String? = null
): String = effectiveLevel(model, scoped ?: perModel ?: defaultLevel ?: current ?: "medium")

fun nextThinkingLevel(model: Model, current: String): String? {
    if (model.fields["reasoning"] != JsonPrimitive(true)) return null
    val levels = availableThinkingLevels(model)
    if (levels.isEmpty()) return null
    return levels[(levels.indexOf(current) + 1) % levels.size]
}
