@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.cli

import kotlin.js.json
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

@JsExport
fun jsParseCliArgs(args: Array<String>): dynamic {
    val parsed = parseArgs(args.asList())
    val result = JSON.parse<dynamic>(parsed.options.toString())
    val unknown: dynamic = js("new Map()")
    for ((name, value) in parsed.unknownFlags) unknown.set(name, JSON.parse<dynamic>(value.toString()))
    result.unknownFlags = unknown
    result.messages = parsed.messages.toTypedArray()
    result.fileArgs = parsed.fileArgs.toTypedArray()
    result.resumeFlags = parsed.resumeFlags.toTypedArray()
    result.diagnostics = parsed.diagnostics.map { json("type" to it.type, "message" to it.message) }.toTypedArray()
    return result
}

@JsExport
fun jsIsValidThinkingLevel(level: String): Boolean = isValidThinkingLevel(level)

@JsExport
fun jsNormalizeSessionName(value: String): dynamic = normalizeSessionName(value) ?: undefined

@JsExport
fun jsBuildInitialMessage(input: dynamic): dynamic {
    val messages = (input.parsed.messages as Array<String>).asList()
    val images = if (input.fileImages == null) null else {
        Json.parseToJsonElement(JSON.stringify(input.fileImages)).jsonArray.map { it.jsonObject }
    }
    val result = buildInitialMessage(messages, input.fileText as? String, images, input.stdinContent as? String)
    if (messages.isNotEmpty()) input.parsed.messages.shift()
    return json(
        "initialMessage" to (result.initialMessage ?: undefined),
        "initialImages" to (if (result.initialImages == null) undefined else input.fileImages),
    )
}
