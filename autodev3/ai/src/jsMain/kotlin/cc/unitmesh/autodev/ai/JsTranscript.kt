@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai

import kotlin.js.json
import kotlinx.serialization.json.*

private fun read(value: dynamic): JsonObject = Json.parseToJsonElement(JSON.stringify(value)).jsonObject
private fun output(value: JsonElement): dynamic = JSON.parse<dynamic>(value.toString())
private fun history(values: dynamic): List<Message> = List(values.length as Int) { Message(read(values[it])) }
private fun List<Message>.export(): dynamic = map { output(it.fields) }.toTypedArray()
private fun declaration(value: dynamic) = ToolDeclaration(
    value.name, value.description, read(value.parameters),
    if (value.constrainedSampling == null) null else Json.parseToJsonElement(JSON.stringify(value.constrainedSampling))
)
private fun declarations(values: dynamic): List<ToolDeclaration> =
    if (values == null) emptyList() else List(values.length as Int) { declaration(values[it]) }

@JsExport
@JsName("contentText")
fun jsContentText(content: dynamic, separator: String = "\n") =
    contentText(Json.parseToJsonElement(JSON.stringify(content)), separator)

@JsExport fun normalizeContext(context: dynamic): dynamic {
    val header = Transcript.initial(context.systemPrompt as? String, declarations(context.tools))
    // The host retains message identity. Prepending a system header never mutates the caller's array.
    val messages = if (header == null) context.messages
        else arrayOf<Any?>(output(header.fields)).asDynamic().concat(context.messages)
    return json("messages" to messages)
}

@JsExport fun getCurrentTools(values: dynamic): dynamic =
    output(JsonArray(Transcript.tools(history(values)).values.toList()))

@JsExport fun getCurrentSystemMessage(values: dynamic): dynamic =
    Transcript.currentSystem(history(values))?.let { output(it.fields) } ?: undefined

@JsExport fun getCurrentSystemPrompt(values: dynamic) = Transcript.systemPrompt(history(values))

@JsExport fun getSystemMessageText(message: dynamic) = Transcript.systemPrompt(listOf(Message(read(message))))

@JsExport fun renderSystemMessageUpdate(message: dynamic) = Transcript.renderUpdate(Message(read(message)))

@JsExport fun collapseSystemMessages(context: dynamic): dynamic =
    json("messages" to Transcript.collapse(history(context.messages)).export())

@JsExport fun resolveTranscript(context: dynamic, supportsMidConvoSystemMessages: dynamic = undefined): dynamic =
    if (supportsMidConvoSystemMessages == true) context else collapseSystemMessages(context)

@JsExport fun toToolDeclaration(tool: dynamic): dynamic = output(declaration(tool).toJson())

@JsExport fun declarationsEqual(left: dynamic, right: dynamic) = declaration(left) == declaration(right)

@JsExport fun getToolStateChanges(previous: dynamic, current: dynamic): dynamic {
    val changes = Transcript.changes(declarations(previous).associate { it.name to it.toJson() }, declarations(current))
    return json(
        "toolsAdded" to output(JsonArray(changes.added)),
        "toolsRemoved" to changes.removed.map { json("name" to it) }.toTypedArray()
    )
}

@JsExport fun hasToolRedefinitions(messages: dynamic) = Transcript.hasRedefinitions(history(messages))
@JsExport fun hasNonAdditiveToolChanges(messages: dynamic) = Transcript.hasNonAdditiveChanges(history(messages))
@JsExport fun resolveTranscriptTools(messages: dynamic, support: String): dynamic {
    val projection = Transcript.projectTools(history(messages), ToolHistorySupport.valueOf(support.uppercase()))
    return json(
        "requestTools" to output(JsonArray(projection.requestTools)),
        "foldedSystemMessages" to projection.foldedSystemMessages
    )
}
