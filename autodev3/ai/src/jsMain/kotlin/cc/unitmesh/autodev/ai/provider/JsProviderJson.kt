package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.normalizeContext
import kotlinx.serialization.json.*

// Avoid JSON round trips on every partial. In particular, string prefixes may be shared by the JS runtime.
internal fun providerJson(value: JsonElement): dynamic = when (value) {
    is JsonPrimitive -> if (value.isString) value.content else JSON.parse<dynamic>(value.toString())
    is JsonArray -> Array<Any?>(value.size) { providerJson(value[it]) }
    is JsonObject -> {
        val result: dynamic = js("({})")
        for ((key, field) in value) {
            val item = providerJson(field)
            if (key == "__proto__") {
                js("Object.defineProperty(result, key, { value: item, enumerable: true, writable: true, configurable: true })")
            } else result[key] = item
        }
        result
    }
}

internal fun providerMessages(context: dynamic): List<Message> {
    val values = normalizeContext(context).messages
    return List(values.length as Int) { Message(Json.parseToJsonElement(JSON.stringify(values[it])).jsonObject) }
}
