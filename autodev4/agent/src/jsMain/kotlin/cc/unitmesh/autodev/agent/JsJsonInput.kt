package cc.unitmesh.autodev.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.floor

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
    rawJsonElement(value)?.let { return it }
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

private fun rawJsonElement(value: dynamic): JsonElement? {
    if (value === null || jsTypeOf(value) != "object") return null
    val check = js("JSON").isRawJSON
    if (jsTypeOf(check) != "function") return null
    if (check.call(js("JSON"), value) != true) return null
    return Json.parseToJsonElement(value.rawJSON.unsafeCast<String>())
}

private fun unbox(value: dynamic): dynamic {
    if (value === null || jsTypeOf(value) != "object") return value
    val kind = boxedKind(value) ?: return value
    val slot = primitiveSlot(value, kind)
    // Proxies and prototype clones can look boxed but lack the internal slot.
    if (slot === undefined) return value
    return when (kind) {
        "String" -> js("String")(value)
        "Number" -> toNumber(value)
        else -> slot
    }
}

private fun boxedKind(value: dynamic): String? {
    val kind = boxedKindFn(value)
    return if (kind == null) null else kind.unsafeCast<String>()
}

// Unary plus uses ToNumber, which rejects BigInt instead of silently narrowing it.
private val toNumber: dynamic = js("(function(x) { return +x; })")

// Same-realm instanceof, then a prototype walk for VM boxed values.
private val boxedKindFn: dynamic = js(
    """
    (function(v) {
      if (Array.isArray(v) || Object.getPrototypeOf(v) === Object.prototype) return null;
      if (v instanceof String) return "String";
      if (v instanceof Number) return "Number";
      if (v instanceof Boolean) return "Boolean";
      if (typeof BigInt === "function" && v instanceof BigInt) return "BigInt";
      var proto = Object.getPrototypeOf(v);
      for (var depth = 0; proto !== null && depth < 8; depth++) {
        var desc = Object.getOwnPropertyDescriptor(proto, "constructor");
        var ctor = desc && desc.value;
        if (typeof ctor === "function" && proto === ctor.prototype) {
          var name = ctor.name;
          if (name === "String" || name === "Number" || name === "Boolean" || name === "BigInt") return name;
        }
        proto = Object.getPrototypeOf(proto);
      }
      return null;
    })
    """
)

private fun primitiveSlot(value: dynamic, kind: String): dynamic {
    val reader = when (kind) {
        "String" -> js("String.prototype.valueOf")
        "Number" -> js("Number.prototype.valueOf")
        "Boolean" -> js("Boolean.prototype.valueOf")
        else -> js("typeof BigInt === 'function' ? BigInt.prototype.valueOf : null")
    }
    if (reader == null) return undefined
    return try {
        reader.call(value)
    } catch (_: Throwable) {
        undefined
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
    val length = toLength(value.length)
    return JsonArray(List(length) { index -> jsonProperty(value, index.toString(), stack) ?: JsonNull })
}

internal fun toLength(raw: dynamic): Int {
    val number = toNumber(raw).unsafeCast<Double>()
    // ToLength: NaN and non-positive values become 0; fractions truncate toward zero.
    if (!(number > 0.0)) return 0
    val length = floor(number)
    if (length > Int.MAX_VALUE) {
        js("throw new RangeError('Invalid array length')")
        error("Invalid array length")
    }
    return length.toInt()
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
