@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import kotlin.js.json
import cc.unitmesh.autodev.agent.asJs

@JsExport
val jsVirtualModelApi: String = VIRTUAL_MODEL_API

@JsExport
val jsVirtualModelStateEntry: String = VIRTUAL_MODEL_STATE_ENTRY

@JsExport
fun jsIsVirtualModel(model: dynamic): Boolean = isVirtualModel(text(model?.api))

@JsExport
fun jsFindLatestResponse(messages: dynamic): dynamic {
    val items = list(messages)
    val index = findLatestResponseIndex(items.size, { text(items[it]?.role) }, { text(items[it]?.stopReason) })
    return if (index == null) undefined else items[index]
}

@JsExport
fun jsGetBranchSelection(branch: dynamic, getModel: dynamic): dynamic {
    val entries = list(branch)
    val records = branchView(entries.size) { projectDynamic(entries[it]) }
    val selection = projectedSelection(records) { provider, modelId ->
        val model = getModel(provider, modelId)
        if (model == null) null else text(model.api)
    } ?: return undefined
    return json("provider" to selection.provider, "modelId" to selection.modelId)
}

@JsExport
fun jsGetVirtualModelState(branch: dynamic, provider: String, modelId: String): dynamic {
    val entries = list(branch)
    val index = findVirtualModelStateIndex(branchView(entries.size) { projectDynamic(entries[it]) }, provider, modelId) ?: return undefined
    return entries[index].data.state
}

@JsExport
fun jsCreateVirtualModel(definition: dynamic): dynamic = asJs(createVirtualModel(
    VirtualModelSpec(
        provider = text(definition?.provider) ?: "",
        id = text(definition?.id) ?: "",
        name = text(definition?.name) ?: "",
        thinkingLevels = strings(definition?.thinkingLevels),
        contextWindow = integer(definition?.contextWindow),
        maxTokens = integer(definition?.maxTokens),
        input = strings(definition?.input),
    )
).fields)

private fun list(value: dynamic): Array<dynamic> {
    if (value == null) return emptyArray()
    return value.unsafeCast<Array<dynamic>>()
}

private fun text(value: dynamic): String? = value as? String

private fun integer(value: dynamic): Int? = (value as? Number)?.toInt()

private fun strings(value: dynamic): List<String>? {
    if (value == null) return null
    return list(value).map { text(it) ?: "" }
}

private fun projectDynamic(entry: dynamic): VirtualBranchRecord {
    val message = entry?.message
    val data = entry?.data
    return VirtualBranchRecord(
        type = text(entry?.type),
        provider = text(entry?.provider),
        modelId = text(entry?.modelId),
        role = text(message?.role),
        api = text(message?.api),
        messageProvider = text(message?.provider),
        messageModel = text(message?.model),
        customType = text(entry?.customType),
        stateProvider = text(data?.provider),
        stateModelId = text(data?.modelId),
    )
}
