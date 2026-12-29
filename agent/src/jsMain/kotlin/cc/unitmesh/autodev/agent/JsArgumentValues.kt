package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.schema.jsonToValue
import cc.unitmesh.autodev.schema.schemaToJson
import cc.unitmesh.autodev.schema.valueToJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

internal fun schemaDocument(schema: dynamic): JsonObject = schemaToJson(schema).jsonObject

internal fun argumentDocument(value: dynamic): JsonElement = valueToJson(value)

internal fun clonedArgumentDocument(value: dynamic): JsonElement {
    val cloned = try {
        js("structuredClone")(value)
    } catch (failure: dynamic) {
        val message = failure?.message
        throw IllegalArgumentException(if (message != null) message as String else js("String")(failure) as String)
    }
    return valueToJson(cloned)
}

internal fun argumentValue(element: JsonElement): dynamic = jsonToValue(element)

internal fun argumentObject(value: dynamic): JsonObject {
    val document = argumentDocument(value)
    return document as? JsonObject ?: asObject(value)
}

private fun ownCopyWithout(raw: dynamic, skip: String): dynamic {
    val copy = js("Object").create(null)
    val keys = js("Object").keys(raw)
    for (index in 0 until keys.length as Int) {
        val key = keys[index] as String
        if (key != skip) copy[key] = raw[key]
    }
    return copy
}

internal fun callFields(raw: dynamic): JsonObject {
    val fields = asObject(ownCopyWithout(raw, "arguments")).toMutableMap()
    if (raw.arguments !== undefined) fields["arguments"] = argumentDocument(raw.arguments)
    return JsonObject(fields)
}

internal fun messageFields(raw: dynamic): JsonObject {
    val content = raw?.content
    if (raw?.role !== "assistant" || !(js("Array").isArray(content) as Boolean)) {
        return asObject(raw)
    }
    val copy = ownCopyWithout(raw, "content")
    val blocks = js("[]")
    val length = toLength(content.length)
    for (index in 0 until length) {
        val block = content[index]
        if (block != null && block !== undefined && block.type === "toolCall") {
            blocks.push(ownCopyWithout(block, "arguments"))
        } else {
            blocks.push(block)
        }
    }
    copy.content = blocks
    val fields = asObject(copy).toMutableMap()
    val converted = fields["content"] as? JsonArray ?: return JsonObject(fields)
    fields["content"] = JsonArray(converted.mapIndexed { index, item ->
        val block = content[index]
        if (item is JsonObject && block != null && block !== undefined && block.type === "toolCall" &&
            block.arguments !== undefined
        ) {
            JsonObject(item + ("arguments" to argumentDocument(block.arguments)))
        } else item
    })
    return JsonObject(fields)
}
