@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.schema

import kotlinx.serialization.json.*

private val declarations: dynamic = js("new WeakMap()")

private fun snapshot(schema: dynamic): JsonObject {
    val cached = declarations.get(schema)
    if (cached != null) return cached.unsafeCast<JsonObject>()
    val result = schemaToJson(schema).jsonObject
    declarations.set(schema, result)
    return result
}

@JsExport
fun jsValidateToolArguments(tool: dynamic, call: dynamic): dynamic {
    val name = call.name as String
    val error = call.argumentsError as? String
    require(error.isNullOrEmpty()) { "Invalid arguments for tool \"$name\": $error" }
    val schema = snapshot(tool.parameters)
    val input = valueToJson(call.arguments).jsonObject
    val refs = SchemaIndex(schema)
    val converted = validateWithPattern(name, schema, input, refs) { pattern, text ->
        sharedJsRegex(pattern).test(text) as Boolean
    }
    return jsonToValue(converted)
}

@JsExport
fun jsValidateToolCall(tools: dynamic, call: dynamic): dynamic {
    for (index in 0 until tools.length as Int) {
        if (tools[index].name == call.name) return jsValidateToolArguments(tools[index], call)
    }
    error("Tool \"${call.name}\" not found")
}
