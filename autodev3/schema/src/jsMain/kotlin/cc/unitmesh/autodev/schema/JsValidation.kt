@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.schema

import kotlinx.serialization.json.*

private val declarations: dynamic = js("new WeakMap()")

// BigInt and undefined have no JSON encoding. Restore them only on the JS boundary.
private fun restoreTypes(schema: JsonObject, value: JsonElement, result: dynamic): dynamic {
    when ((schema["type"] as? JsonPrimitive)?.content) {
        "bigint" -> return js("BigInt")(value.jsonPrimitive.content)
        "undefined" -> return undefined
    }
    if (value is JsonObject) {
        val fields = (schema["properties"] as? JsonObject).orEmpty()
        for ((key, child) in value) {
            val rule = fields[key] as? JsonObject ?: continue
            result[key] = restoreTypes(rule, child, result[key])
        }
    } else if (value is JsonArray && schema["items"] is JsonObject) {
        val items = schema.getValue("items").jsonObject
        for ((index, item) in value.withIndex()) {
            result[index] = restoreTypes(items, item, result[index])
        }
    }
    return result
}

private fun snapshot(schema: dynamic): JsonObject {
    val cached = declarations.get(schema)
    if (cached != null) return cached.unsafeCast<JsonObject>()
    val result = Json.parseToJsonElement(JSON.stringify(schema)).jsonObject
    declarations.set(schema, result)
    return result
}

@JsExport
fun jsValidateToolArguments(tool: dynamic, call: dynamic): dynamic {
    val name = call.name as String
    val error = call.argumentsError as? String
    require(error.isNullOrEmpty()) { "Invalid arguments for tool \"$name\": $error" }
    val schema = snapshot(tool.parameters)
    val input = Json.parseToJsonElement(JSON.stringify(call.arguments)).jsonObject
    val converted = validateWithPattern(name, schema, input) { pattern, text ->
        // Fall back to a non-Unicode regexp for legacy ECMAScript patterns.
        val matcher = try {
            js("RegExp")(pattern, "u")
        } catch (_: dynamic) {
            js("RegExp")(pattern)
        }
        matcher.test(text) as Boolean
    }
    return restoreTypes(schema, converted, JSON.parse<dynamic>(converted.toString()))
}

@JsExport
fun jsValidateToolCall(tools: dynamic, call: dynamic): dynamic {
    for (index in 0 until tools.length as Int) {
        if (tools[index].name == call.name) return jsValidateToolArguments(tools[index], call)
    }
    error("Tool \"${call.name}\" not found")
}
