@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai.projection

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import kotlin.js.RegExp
import kotlin.js.json
import kotlinx.serialization.json.*

private fun read(value: dynamic) = Json.parseToJsonElement(JSON.stringify(value)).jsonObject
private fun JsonElement.export(): dynamic = JSON.parse<dynamic>(toString())

@JsExport
fun jsTransformMessages(messages: dynamic, model: dynamic, normalizeToolCallId: dynamic = undefined): dynamic {
    val history = List(messages.length as Int) { Message(read(messages[it])) }
    val normalize: ToolCallIdNormalizer? = if (normalizeToolCallId == null) null else { id, _, source ->
        normalizeToolCallId(id, model, source.fields.export()) as String
    }
    val projected = transformMessages(history, Model(read(model)), normalize)
    return JsonArray(projected.map { it.fields }).export()
}

@JsExport
fun jsSplitErrorToolResultImages(message: dynamic): dynamic {
    val split = splitErrorToolResultImages(Message(read(message))) ?: return undefined
    return json(
        "content" to JsonArray(split.content).export(),
        "caption" to split.caption,
        "images" to JsonArray(split.images).export(),
    )
}

@JsExport
fun jsIsContextOverflow(message: dynamic, contextWindow: Int? = null): Boolean =
    isContextOverflow(Message(read(message)), contextWindow)

@JsExport
fun jsIsRecoverableLength(message: dynamic, desiredMaxOutput: Int): Boolean =
    isRecoverableLength(Message(read(message)), desiredMaxOutput)

@JsExport
fun jsGetOverflowPatterns(): dynamic = getOverflowPatterns().map { RegExp(it.pattern, "i") }.toTypedArray()
