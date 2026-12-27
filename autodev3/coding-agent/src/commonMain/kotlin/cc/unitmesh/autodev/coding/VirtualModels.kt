package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.coding.session.SessionManager
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** API id of virtual catalog entries. Requests for it fail unless routed first. */
const val VIRTUAL_MODEL_API = "pi-virtual"

/** Custom entry type that stores router state on the session branch. */
const val VIRTUAL_MODEL_STATE_ENTRY = "pi.virtual-model-state"

private val THINKING_LEVELS = listOf("off", "minimal", "low", "medium", "high", "xhigh", "max")

data class BranchSelection(val provider: String, val modelId: String)

data class VirtualModelSpec(
    val provider: String,
    val id: String,
    val name: String,
    val thinkingLevels: List<String>? = null,
    val contextWindow: Int? = null,
    val maxTokens: Int? = null,
    val input: List<String>? = null,
)

/** Projected session entry. Callers keep the original record and only copy fields the algorithms read. */
internal data class VirtualBranchRecord(
    val type: String? = null,
    val provider: String? = null,
    val modelId: String? = null,
    val role: String? = null,
    val api: String? = null,
    val messageProvider: String? = null,
    val messageModel: String? = null,
    val customType: String? = null,
    val stateProvider: String? = null,
    val stateModelId: String? = null,
)

fun isVirtualModel(api: String?): Boolean = api == VIRTUAL_MODEL_API

fun isVirtualModel(model: Model): Boolean = isVirtualModel(model.api)

fun isVirtualModel(model: JsonObject): Boolean = isVirtualModel(model.string("api"))

private fun projectBranchRecord(entry: JsonObject): VirtualBranchRecord {
    val message = entry["message"] as? JsonObject
    val data = entry["data"] as? JsonObject
    return VirtualBranchRecord(
        type = entry.string("type"),
        provider = entry.string("provider"),
        modelId = entry.string("modelId"),
        role = message?.string("role"),
        api = message?.string("api"),
        messageProvider = message?.string("provider"),
        messageModel = message?.string("model"),
        customType = entry.string("customType"),
        stateProvider = data?.string("provider"),
        stateModelId = data?.string("modelId"),
    )
}

/**
 * Latest successful assistant message. Failed or aborted requests, including failed routing, are skipped.
 * Returns the original list element so callers keep message identity.
 */
fun findLatestResponseIndex(
    size: Int,
    roleAt: (Int) -> String?,
    stopReasonAt: (Int) -> String?,
): Int? {
    for (i in size - 1 downTo 0) {
        if (roleAt(i) == "assistant" && stopReasonAt(i) != "error" && stopReasonAt(i) != "aborted") return i
    }
    return null
}

fun findLatestResponse(messages: List<JsonObject>): JsonObject? {
    val index = findLatestResponseIndex(messages.size, { messages[it].string("role") }, { messages[it].string("stopReason") })
    return index?.let { messages[it] }
}

/**
 * Selection recorded by a session branch. A virtual model_change holds until the next model_change,
 * because later responses name the physical models it routed to. Otherwise the latest physical
 * response wins. An unregistered virtual model does not hold, so selection falls back to that
 * physical response. Only the last model_change can hold, so [lookupApi] runs at most once.
 */
internal fun projectedSelection(
    branch: List<VirtualBranchRecord>,
    lookupApi: (provider: String, modelId: String) -> String?,
): BranchSelection? {
    for (i in branch.indices.reversed()) {
        val entry = branch[i]
        if (entry.type == "model_change") {
            return selection(entry.provider, entry.modelId)
        }
        if (entry.type == "message" && entry.role == "assistant" && !isVirtualModel(entry.api)) {
            val response = selection(entry.messageProvider, entry.messageModel)
            val change = findLastModelChange(branch, i)
            val api = change?.let { lookupApi(it.provider, it.modelId) }
            return if (change != null && isVirtualModel(api)) change else response
        }
    }
    return null
}

internal fun branchView(length: Int, read: (Int) -> VirtualBranchRecord): List<VirtualBranchRecord> =
    object : AbstractList<VirtualBranchRecord>() {
        override val size = length
        override fun get(index: Int) = read(index)
    }

private fun List<JsonObject>.records() = branchView(size) { projectBranchRecord(get(it)) }

fun getBranchSelection(
    branch: List<JsonObject>,
    getModel: (provider: String, modelId: String) -> Model?,
): BranchSelection? = projectedSelection(branch.records()) { provider, modelId -> getModel(provider, modelId)?.api }

private fun findLastModelChange(branch: List<VirtualBranchRecord>, before: Int): BranchSelection? {
    for (i in before - 1 downTo 0) {
        val entry = branch[i]
        if (entry.type == "model_change") return selection(entry.provider, entry.modelId)
    }
    return null
}

private fun selection(provider: String?, modelId: String?): BranchSelection? {
    if (provider == null || modelId == null) return null
    return BranchSelection(provider, modelId)
}

/** Only record a missing switch to or from a router. A redirected response is not a user selection. */
internal fun SessionManager.recordSelection(live: Model, lookup: (String, String) -> Model?) {
    val recorded = getBranchSelection(getBranch(), lookup) ?: return
    if (live.provider == recorded.provider && live.id == recorded.modelId) return
    if (isVirtualModel(live) || lookup(recorded.provider, recorded.modelId)?.api == VIRTUAL_MODEL_API) {
        appendModelChange(live.provider, live.id)
    }
}

/** Index of the latest matching router-state entry, or null when the branch has none. */
internal fun findVirtualModelStateIndex(branch: List<VirtualBranchRecord>, provider: String, modelId: String): Int? {
    for (i in branch.indices.reversed()) {
        val entry = branch[i]
        if (entry.type != "custom" || entry.customType != VIRTUAL_MODEL_STATE_ENTRY) continue
        if (entry.stateProvider == provider && entry.stateModelId == modelId) return i
    }
    return null
}

fun getVirtualModelState(branch: List<JsonObject>, provider: String, modelId: String): JsonElement? {
    val index = findVirtualModelStateIndex(branch.records(), provider, modelId) ?: return null
    return (branch[index]["data"] as? JsonObject)?.get("state")
}

/** Build the catalog entry of a virtual model. */
fun createVirtualModel(spec: VirtualModelSpec): Model {
    val levels = spec.thinkingLevels ?: listOf("off")
    val offered = levels.toSet()
    return Model(buildJsonObject {
        put("id", spec.id)
        put("name", spec.name)
        put("api", VIRTUAL_MODEL_API)
        put("provider", spec.provider)
        put("baseUrl", "")
        put("reasoning", levels.any { it != "off" })
        putJsonObject("thinkingLevelMap") {
            for (level in THINKING_LEVELS) {
                if (level in offered) put(level, level) else put(level, JsonNull)
            }
        }
        putJsonArray("input") {
            for (kind in spec.input ?: listOf("text", "image")) add(JsonPrimitive(kind))
        }
        putJsonObject("cost") {
            put("input", 0)
            put("output", 0)
            put("cacheRead", 0)
            put("cacheWrite", 0)
        }
        put("contextWindow", spec.contextWindow ?: 0)
        put("maxTokens", spec.maxTokens ?: 0)
    })
}
