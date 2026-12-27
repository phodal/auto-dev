package cc.unitmesh.autodev.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Convert a JS value with JSON.stringify semantics, without building a JSON string.
fun asJson(value: dynamic): JsonElement {
    val holder = js("Object").create(null)
    holder[""] = value
    return jsonProperty(holder, "", js("new Set()")) ?: omittedRoot()
}

private fun omittedRoot(): Nothing {
    js("throw new TypeError('JSON value is undefined')")
    error("JSON value is undefined")
}

private fun jsonProperty(holder: dynamic, key: String, stack: dynamic): JsonElement? {
    var value = holder[key]
    value = applyToJson(value, key)
    value = unbox(value)
    return jsonValue(value, stack)
}

private fun applyToJson(value: dynamic, key: String): dynamic {
    if (!isObjectOrBigInt(value)) return value
    val toJSON = value.toJSON
    return if (jsTypeOf(toJSON) == "function") toJSON.call(value, key) else value
}

private fun isObjectOrBigInt(value: dynamic): Boolean {
    if (value === null || value === undefined) return false
    val type = jsTypeOf(value)
    return type == "object" || type == "function" || type == "bigint"
}

private fun unbox(value: dynamic): dynamic {
    if (value === null || jsTypeOf(value) != "object") return value
    return unboxWith(value, js("String")) ?: unboxWith(value, js("Number"))
        ?: unboxWith(value, js("Boolean")) ?: unboxWith(value, js("BigInt")) ?: value
}

private fun unboxWith(value: dynamic, ctor: dynamic): dynamic {
    if (!js("(function(v,c){return v instanceof c})")(value, ctor).unsafeCast<Boolean>()) return null
    return try {
        ctor.prototype.valueOf.call(value)
    } catch (_: Throwable) {
        null
    }
}

private fun jsonValue(value: dynamic, stack: dynamic): JsonElement? {
    if (value === null) return JsonNull
    if (value === undefined) return null
    return when (jsTypeOf(value)) {
        "boolean" -> JsonPrimitive(value.unsafeCast<Boolean>())
        "string" -> JsonPrimitive(value.unsafeCast<String>())
        "number" -> jsonNumber(value)
        "bigint" -> bigintError()
        "undefined", "symbol", "function" -> null
        else -> jsonContainer(value, stack)
    }
}

private fun jsonNumber(value: dynamic): JsonElement {
    val number = value.unsafeCast<Double>()
    // JSON.stringify(-0) returns 0. Keep +0 so JsonPrimitive matches parse.
    if (!number.isFinite()) return JsonNull
    return JsonPrimitive(if (number == 0.0) 0.0 else number)
}

private fun jsonContainer(value: dynamic, stack: dynamic): JsonElement {
    if (stack.has(value).unsafeCast<Boolean>()) circularError()
    stack.add(value)
    try {
        return if (js("Array").isArray(value).unsafeCast<Boolean>()) jsonArray(value, stack)
        else jsonObject(value, stack)
    } finally {
        stack.delete(value)
    }
}

private fun jsonArray(value: dynamic, stack: dynamic): JsonArray {
    val length = value.length as Int
    return JsonArray(List(length) { index -> jsonProperty(value, index.toString(), stack) ?: JsonNull })
}

private fun jsonObject(value: dynamic, stack: dynamic): JsonObject {
    val keys = js("Object").keys(value)
    val size = keys.length as Int
    val fields = LinkedHashMap<String, JsonElement>(size)
    for (index in 0 until size) {
        val key = keys[index] as String
        val item = jsonProperty(value, key, stack) ?: continue
        fields[key] = item
    }
    return JsonObject(fields)
}

private fun bigintError(): Nothing {
    js("throw new TypeError('Do not know how to serialize a BigInt')")
    error("BigInt")
}

private fun circularError(): Nothing {
    js("throw new TypeError('Converting circular structure to JSON')")
    error("circular")
}
