@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.serialization.json.*

@JsExport
fun jsConvertChatMessages(model: dynamic, context: dynamic, compat: dynamic = undefined): dynamic {
    fun read(value: dynamic) = Json.parseToJsonElement(JSON.stringify(value)).jsonObject
    val target = Model(read(model))
    val values = normalizeContext(context).messages
    val history = List(values.length as Int) { Message(read(values[it])) }
    val settings = target.chatCompat(if (compat == null) null else read(compat))
    return JSON.parse<dynamic>(JsonArray(ChatPrompt(target, history, settings).messages()).toString())
}
