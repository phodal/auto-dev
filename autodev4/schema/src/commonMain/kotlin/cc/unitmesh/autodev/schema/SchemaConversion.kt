@file:OptIn(ExperimentalSerializationApi::class)

package cc.unitmesh.autodev.schema

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.booleanOrNull
import kotlin.math.truncate

private const val DEFAULT_BASE = "https://json-schema.invalid/root.json"
private const val REF = "\$ref"
private val INTEGER = Regex("-?(?:0|[1-9][0-9]*)")
private val BIGINT_N = Regex("-?(?:0|[1-9][0-9]*)n")
private val BIGINT_FLOAT = Regex("-?(?:0|[1-9][0-9]*)\\.[0-9]+")
private const val MAX_SAFE = 9007199254740991L
private const val MIN_SAFE = -9007199254740991L

/** Pi's second coercion pass, also used independently by schema consumers. */
internal class SchemaConverter(
    private val index: SchemaIndex,
    private val matches: (String, String) -> Boolean,
    private val check: (JsonElement, JsonElement) -> Boolean,
) {
    private val enteredNodes = mutableListOf<JsonElement>()
    private val enteredValues = mutableListOf<JsonElement>()
    private var cuts = 0
    private val memoNodes = mutableListOf<JsonElement>()
    private val memoTables = mutableListOf<MutableList<Pair<JsonElement, JsonElement>>>()

    fun convertOnly(schema: JsonElement, value: JsonElement): JsonElement = try {
        convert(schema, DEFAULT_BASE, value)
    } finally {
        enteredNodes.clear()
        enteredValues.clear()
        memoNodes.clear()
        memoTables.clear()
        cuts = 0
    }

    private fun convert(node: JsonElement, base: String, value: JsonElement): JsonElement {
        val schema = node as? JsonObject ?: return value
        val b = index.baseFor(schema, base)
        val ref = (schema[REF] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (ref != null) {
            val target = index.resolve(ref, b) ?: return value
            return if (target.node is JsonObject) reenter(target.node, target.base, value, true) else value
        }
        return convertNode(schema, b, value)
    }

    private fun convertNode(node: JsonObject, base: String, value: JsonElement): JsonElement {
        if ("const" in node) return convertLiteral(node.getValue("const"), value)
        val enumerated = node["enum"] as? JsonArray
        if (enumerated != null) return convertEnum(node, enumerated, base, value)
        val anyOf = node["anyOf"] as? JsonArray
        if (anyOf != null) return convertUnion(node, anyOf, base, value)
        val oneOf = node["oneOf"] as? JsonArray
        if (oneOf != null) return convertUnion(node, oneOf, base, value)
        val allOf = node["allOf"] as? JsonArray
        if (allOf != null) {
            var next = value
            for (member in allOf) next = convert(member, base, next)
            return convertMembers(node, base, next)
        }
        return when ((node["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content) {
            "string" -> tryString(value) ?: value
            "number" -> tryNumber(value) ?: value
            "integer" -> tryNumber(value)?.let { truncNumber(it) } ?: value
            "boolean" -> tryBoolean(value) ?: value
            "null" -> tryNull(value) ?: value
            "bigint" -> tryBigInt(value) ?: value
            "undefined" -> tryUndefined(value) ?: value
            "array" -> convertArray(node, base, value)
            "object" -> convertObject(node, base, value)
            null -> when {
                "type" in node -> value
                node["properties"] != null || node["patternProperties"] != null -> convertObject(node, base, value)
                node["items"] != null || node["prefixItems"] != null -> convertArray(node, base, value)
                else -> value
            }
            else -> value
        }
    }

    private fun convertEnum(
        node: JsonObject,
        values: JsonArray,
        base: String,
        value: JsonElement,
    ): JsonElement {
        if (values.any { sameValue(it, value) }) return value
        for (member in values) {
            val candidate = convertLiteral(member, value)
            if (!sameValue(candidate, value) && passes(node, candidate)) return candidate
        }
        return value
    }

    private fun convertUnion(
        node: JsonObject,
        branches: JsonArray,
        base: String,
        value: JsonElement,
    ): JsonElement {
        if (branches.any { passes(it, value) }) return convertMembers(node, base, value)
        for (branch in branches) {
            val candidate = convertMembers(node, base, convert(branch, base, value))
            if (passes(node, candidate)) return candidate
        }
        return convertMembers(node, base, value)
    }

    private fun convertMembers(node: JsonObject, base: String, value: JsonElement): JsonElement {
        val declares = node["properties"] != null ||
            node["patternProperties"] != null ||
            node["additionalProperties"] != null
        return if (declares) convertObject(node, base, value) else value
    }

    private fun convertArray(node: JsonObject, base: String, value: JsonElement): JsonElement {
        val items = node["items"]
        val prefix = when {
            items is JsonArray -> items
            node["prefixItems"] is JsonArray -> node["prefixItems"] as JsonArray
            else -> null
        }
        if (prefix != null) {
            val array = value as? JsonArray ?: return value
            val rest = if (items is JsonArray) null else items
            return mapItems(array) { item, i ->
                val schema = if (i < prefix.size) prefix[i] else rest
                if (schema == null) item else convert(schema, base, item)
            }
        }
        if (value is JsonArray) {
            return if (items == null) value else mapItems(value) { item, _ -> convert(items, base, item) }
        }
        val item = items
        return JsonArray(listOf(if (item is JsonObject) reenter(item, base, value, false) else value))
    }

    private fun convertObject(node: JsonObject, base: String, value: JsonElement): JsonElement {
        val obj = value as? JsonObject ?: return value
        val properties = node["properties"] as? JsonObject ?: JsonObject(emptyMap())
        val patterns = (node["patternProperties"] as? JsonObject)?.entries?.toList().orEmpty()
        val additional = node["additionalProperties"] as? JsonObject
        var out: MutableMap<String, JsonElement>? = null
        for ((key, field) in obj) {
            if (isUndefined(field)) continue
            var next = field
            var matched = key in properties
            if (matched) next = convert(properties.getValue(key), base, next)
            for ((pattern, schema) in patterns) {
                if (!safeMatch(pattern, key)) continue
                matched = true
                next = convert(schema, base, next)
            }
            if (!matched && additional != null) next = convert(additional, base, next)
            if (next != field) {
                if (out == null) out = obj.toMutableMap()
                out[key] = next
            }
        }
        return if (out == null) value else JsonObject(out)
    }

    private fun reenter(node: JsonElement, base: String, value: JsonElement, memoize: Boolean): JsonElement {
        for (i in enteredNodes.indices) {
            if (enteredNodes[i] === node && sameEntered(enteredValues[i], value)) {
                cuts++
                return value
            }
        }
        if (memoize) memoGet(node, value)?.let { return it }
        val before = cuts
        enteredNodes.add(node)
        enteredValues.add(value)
        val result = try {
            convert(node, base, value)
        } finally {
            enteredNodes.removeAt(enteredNodes.lastIndex)
            enteredValues.removeAt(enteredValues.lastIndex)
        }
        if (memoize && cuts == before) memoPut(node, value, result)
        return result
    }

    private fun passes(node: JsonElement, value: JsonElement): Boolean = try {
        check(node, value)
    } catch (_: Exception) {
        false
    }

    private fun safeMatch(pattern: String, key: String): Boolean = try {
        matches(pattern, key)
    } catch (_: Exception) {
        false
    }

    private fun memoGet(node: JsonElement, value: JsonElement): JsonElement? {
        val index = memoNodes.indexOfFirst { it === node }
        if (index < 0) return null
        return memoTables[index].firstOrNull { sameMemo(it.first, value) }?.second
    }

    private fun memoPut(node: JsonElement, value: JsonElement, result: JsonElement) {
        val index = memoNodes.indexOfFirst { it === node }
        val table = if (index < 0) {
            memoNodes.add(node)
            mutableListOf<Pair<JsonElement, JsonElement>>().also { memoTables.add(it) }
        } else {
            memoTables[index]
        }
        table.removeAll { sameMemo(it.first, value) }
        table.add(value to result)
    }
}

private fun convertLiteral(literal: JsonElement, value: JsonElement): JsonElement {
    if (sameValue(literal, value)) return value
    val result = when {
        isJsonString(literal) -> tryString(value)
        finiteNumber(literal) != null -> tryNumber(value)
        jsonBoolean(literal) != null -> tryBoolean(value)
        isBigInt(literal) -> tryBigInt(value)
        else -> null
    } ?: return value
    return if (sameValue(result, literal)) result else value
}

private fun tryString(value: JsonElement): JsonElement? {
    if (isBigInt(value) || jsonBoolean(value) != null || finiteNumber(value) != null) {
        return JsonPrimitive(stringify(value))
    }
    if (value is JsonNull) return JsonPrimitive("null")
    if (isJsonString(value)) return value
    if (isUndefined(value)) return JsonPrimitive("")
    return null
}

private fun tryNumber(value: JsonElement): JsonElement? {
    if (isBigInt(value)) {
        val digits = bigintDigits(value) ?: return null
        val safe = safeInteger(digits) ?: return null
        return numberJson(safe.toDouble())
    }
    jsonBoolean(value)?.let { return numberJson(if (it) 1.0 else 0.0) }
    finiteNumber(value)?.let { return numberJson(it) }
    if (value is JsonNull || isUndefined(value)) return numberJson(0.0)
    if (!isJsonString(value)) return null
    val text = (value as JsonPrimitive).content
    val coerced = jsToNumber(text)
    if (coerced != null && coerced.isFinite()) return numberJson(coerced)
    val lower = text.lowercase()
    if (lower == "false") return numberJson(0.0)
    if (lower == "true") return numberJson(1.0)
    val big = bigIntOfString(text) ?: return null
    val safe = safeInteger(big) ?: return null
    return numberJson(safe.toDouble())
}

private fun tryBigInt(value: JsonElement): JsonElement? {
    if (isBigInt(value)) return value
    jsonBoolean(value)?.let { return bigintJson(if (it) "1" else "0") }
    finiteNumber(value)?.let { number ->
        // BigInt(Math.trunc(number)) uses the exact binary64 integer even beyond Long.MAX_VALUE.
        return exactIntegerDigits(truncate(number))?.let(::bigintJson)
    }
    if (value is JsonNull || isUndefined(value)) return bigintJson("0")
    if (!isJsonString(value)) return null
    val text = (value as JsonPrimitive).content
    bigIntOfString(text)?.let { return bigintJson(it) }
    val lower = text.lowercase()
    return when (lower) {
        "false" -> bigintJson("0")
        "true" -> bigintJson("1")
        else -> null
    }
}

private fun tryUndefined(value: JsonElement): JsonElement? {
    if (isUndefined(value) || value is JsonNull || isBigIntZero(value) ||
        jsonBoolean(value) == false || finiteNumber(value) == 0.0
    ) {
        return undefinedJson()
    }
    if (!isJsonString(value)) return null
    val text = (value as JsonPrimitive).content
    val lower = text.lowercase()
    return if (lower == "undefined" || lower == "null" || text == "" || text == "0") undefinedJson() else null
}

private fun tryBoolean(value: JsonElement): JsonElement? {
    if (isBigInt(value)) {
        val digits = bigintDigits(value) ?: return null
        return when (digits) {
            "0" -> JsonPrimitive(false)
            "1" -> JsonPrimitive(true)
            else -> null
        }
    }
    jsonBoolean(value)?.let { return JsonPrimitive(it) }
    finiteNumber(value)?.let {
        return when (it) {
            0.0 -> JsonPrimitive(false)
            1.0 -> JsonPrimitive(true)
            else -> null
        }
    }
    if (value is JsonNull || isUndefined(value)) return JsonPrimitive(false)
    if (!isJsonString(value)) return null
    val text = (value as JsonPrimitive).content
    val lower = text.lowercase()
    if (lower == "false" || text == "0") return JsonPrimitive(false)
    if (lower == "true" || text == "1") return JsonPrimitive(true)
    return null
}

private fun tryNull(value: JsonElement): JsonElement? {
    if (isBigInt(value)) return if (isBigIntZero(value)) JsonNull else null
    jsonBoolean(value)?.let { return if (!it) JsonNull else null }
    finiteNumber(value)?.let { return if (it == 0.0) JsonNull else null }
    if (value is JsonNull || isUndefined(value)) return JsonNull
    if (!isJsonString(value)) return null
    val text = (value as JsonPrimitive).content
    val lower = text.lowercase()
    return if (lower == "undefined" || lower == "null" || text == "" || text == "0") JsonNull else null
}

private fun bigIntOfString(value: String): String? {
    if (BIGINT_N.matches(value)) return value.dropLast(1)
    if (BIGINT_FLOAT.matches(value)) return value.substringBefore('.')
    if (INTEGER.matches(value)) return value
    return null
}

private fun stringify(value: JsonElement): String = when {
    isBigInt(value) -> bigintDigits(value) ?: "0"
    jsonBoolean(value) != null -> jsonBoolean(value).toString()
    else -> jsNumberString(finiteNumber(value) ?: 0.0)
}

private fun jsNumberString(number: Double): String {
    if (number == 0.0) return "0"
    val truncated = truncate(number)
    return if (truncated == number && number in MIN_SAFE.toDouble()..MAX_SAFE.toDouble()) {
        truncated.toLong().toString()
    } else {
        number.toString()
    }
}

private fun truncNumber(value: JsonElement): JsonElement {
    val number = finiteNumber(value) ?: return value
    return numberJson(truncate(number))
}

private fun numberJson(number: Double): JsonElement = when {
    number == 0.0 -> if (1.0 / number < 0.0) JsonUnquotedLiteral("-0") else JsonPrimitive(0)
    truncate(number) == number && number in Long.MIN_VALUE.toDouble()..Long.MAX_VALUE.toDouble() ->
        JsonPrimitive(number.toLong())
    else -> JsonPrimitive(number)
}

private fun bigintJson(digits: String): JsonElement = JsonUnquotedLiteral(digits + "n")

private fun undefinedJson(): JsonElement = JsonUnquotedLiteral("undefined")

private fun jsToNumber(text: String): Double? {
    val s = text.trim()
    if (s.isEmpty()) return 0.0
    if (s == "Infinity" || s == "+Infinity") return Double.POSITIVE_INFINITY
    if (s == "-Infinity") return Double.NEGATIVE_INFINITY
    val radix = when {
        s.startsWith("0x") || s.startsWith("0X") -> 16
        s.startsWith("0o") || s.startsWith("0O") -> 8
        s.startsWith("0b") || s.startsWith("0B") -> 2
        else -> 0
    }
    if (radix != 0) {
        val digits = s.drop(2)
        if (digits.isEmpty()) return null
        val parsed = digits.toLongOrNull(radix) ?: return null
        return parsed.toDouble()
    }
    return s.toDoubleOrNull()
}

// Final coercion is deliberately narrower than the preceding TypeBox conversion.
internal fun coercePrimitive(value: JsonPrimitive, type: String): JsonElement? {
    val n = finiteNumber(value)
    val bool = jsonBoolean(value)
    val text = value.content.takeIf { value.isString }
    return when (type) {
        "number", "integer" -> {
            val parsed = when {
                value is JsonNull -> 0.0
                bool != null -> if (bool) 1.0 else 0.0
                !text.isNullOrBlank() -> jsToNumber(text)
                else -> null
            } ?: return null
            if (!parsed.isFinite() || type == "integer" && truncate(parsed) != parsed) null else numberJson(parsed)
        }
        "boolean" -> when {
            value is JsonNull || n == 0.0 || text == "false" -> JsonPrimitive(false)
            n == 1.0 || text == "true" -> JsonPrimitive(true)
            else -> null
        }
        "string" -> when {
            value is JsonNull -> JsonPrimitive("")
            n != null || bool != null -> JsonPrimitive(stringify(value))
            else -> null
        }
        "null" -> if (text == "" || n == 0.0 || bool == false) JsonNull else null
        else -> null
    }
}

internal fun mapItems(items: JsonArray, map: (JsonElement, Int) -> JsonElement): JsonArray {
    var out: MutableList<JsonElement>? = null
    for (i in items.indices) {
        val next = map(items[i], i)
        if (next == items[i]) continue
        if (out == null) out = items.toMutableList()
        out[i] = next
    }
    return if (out == null) items else JsonArray(out)
}

private fun sameValue(left: JsonElement, right: JsonElement): Boolean {
    if (left === right) return true
    if (left is JsonObject || left is JsonArray || right is JsonObject || right is JsonArray) return false
    if (left is JsonNull && right is JsonNull) return true
    if (isUndefined(left) && isUndefined(right)) return true
    if (isBigInt(left) && isBigInt(right)) return bigintDigits(left) == bigintDigits(right)
    if (isJsonString(left) && isJsonString(right)) {
        return (left as JsonPrimitive).content == (right as JsonPrimitive).content
    }
    val lb = jsonBoolean(left)
    val rb = jsonBoolean(right)
    if (lb != null && rb != null) return lb == rb
    val ln = finiteNumber(left)
    val rn = finiteNumber(right)
    if (ln != null && rn != null) return ln == rn
    return false
}

private fun sameEntered(left: JsonElement, right: JsonElement): Boolean {
    if (left === right) return true
    if (left is JsonObject || left is JsonArray || right is JsonObject || right is JsonArray) return false
    if (isNaN(left) && isNaN(right)) return true
    if (isNegZero(left) || isNegZero(right)) return isNegZero(left) && isNegZero(right)
    return sameValue(left, right)
}

private fun sameMemo(left: JsonElement, right: JsonElement): Boolean {
    if (left === right) return true
    if (left is JsonObject || left is JsonArray || right is JsonObject || right is JsonArray) return false
    if (isNaN(left) && isNaN(right)) return true
    return sameValue(left, right)
}

private fun isJsonString(value: JsonElement): Boolean = value is JsonPrimitive && value.isString

private fun jsonBoolean(value: JsonElement): Boolean? {
    val primitive = value as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.booleanOrNull
}

private fun finiteNumber(value: JsonElement): Double? {
    val primitive = value as? JsonPrimitive ?: return null
    if (primitive.isString || jsonBoolean(primitive) != null || isBigInt(primitive) || isUndefined(primitive)) {
        return null
    }
    if (isNaN(primitive) || isInfinite(primitive)) return null
    val number = primitive.content.toDoubleOrNull() ?: return null
    return number.takeIf { it.isFinite() }
}

private fun isBigInt(value: JsonElement): Boolean {
    val primitive = value as? JsonPrimitive ?: return false
    return !primitive.isString && BIGINT_N.matches(primitive.content)
}

private fun isUndefined(value: JsonElement): Boolean {
    val primitive = value as? JsonPrimitive ?: return false
    return !primitive.isString && primitive.content == "undefined"
}

private fun isNaN(value: JsonElement): Boolean {
    val primitive = value as? JsonPrimitive ?: return false
    return !primitive.isString && primitive.content == "NaN"
}

private fun isInfinite(value: JsonElement): Boolean {
    val primitive = value as? JsonPrimitive ?: return false
    return !primitive.isString && (primitive.content == "Infinity" || primitive.content == "-Infinity")
}

private fun isNegZero(value: JsonElement): Boolean {
    val number = finiteNumber(value) ?: return false
    return number == 0.0 && 1.0 / number < 0.0
}

private fun isBigIntZero(value: JsonElement): Boolean = isBigInt(value) && bigintDigits(value) == "0"

private fun bigintDigits(value: JsonElement): String? {
    val primitive = value as? JsonPrimitive ?: return null
    if (!isBigInt(primitive)) return null
    return primitive.content.dropLast(1)
}

private fun safeInteger(digits: String): Long? {
    val value = digits.toLongOrNull() ?: return null
    return value.takeIf { it in MIN_SAFE..MAX_SAFE }
}
