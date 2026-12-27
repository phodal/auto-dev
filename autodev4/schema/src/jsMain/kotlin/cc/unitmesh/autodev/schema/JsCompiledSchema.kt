@file:OptIn(ExperimentalJsExport::class, ExperimentalSerializationApi::class)

package cc.unitmesh.autodev.schema

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

// JS-only values are encoded as JsonElement the kernel must recognize:
// undefined -> unquoted undefined; bigint n -> unquoted "<n>n";
// NaN/Infinity -> unquoted names; Uint8Array -> object with keys \u0000t=bytes and \u0000d=octets.
private const val BYTES_TAG = "\u0000t"
private const val BYTES_DATA = "\u0000d"
private const val KEY_ESCAPE = "\u0001"
private val INTEGER = Regex("-?(?:0|[1-9][0-9]*)")
private val BOUND_KEYS = setOf("minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "multipleOf")

@JsExport
fun jsCompileSchema(schema: dynamic, options: dynamic = undefined): JsCompiledValidator {
    val opts = if (options == null || options === undefined) null else options
    val draft = stringOption(opts, "draft") ?: "2020-12"
    val document = schemaToJson(schema)
    val remotes = schemaMap(opts)
    val patterns = JsHeldPatterns()
    patterns.bind(document, draft == "7")
    for (remote in remotes.values) patterns.bind(remote, draft == "7")
    val compiled = CompiledSchema(
        schema = document,
        draft = draft,
        schemas = remotes,
        format = formatOption(opts),
        unresolvedRefs = stringOption(opts, "unresolvedRefs") ?: "throw",
        matches = { pattern, input -> jsMatches(patterns, pattern, input) },
    )
    return JsCompiledValidator(compiled, opts != null && opts.coerce == true, document)
}

// Cache only primitive checks. A validator must never retain another caller's schema or callbacks.
private val neutralKeys = setOf(
    "\$schema", "\$comment", "title", "description", "default", "examples", "deprecated",
    "readOnly", "writeOnly", "\$defs", "definitions", "contentEncoding", "contentMediaType",
    "minContains", "maxContains", "\$vocabulary",
)
private val bareTypes = setOf("string", "boolean", "number", "integer", "null", "array", "object", "undefined", "bigint", "bytes")
private val typeChecks = mutableMapOf<String, (dynamic) -> Boolean>()

private fun checkFor(document: JsonElement, compiled: CompiledSchema): (dynamic) -> Boolean {
    if (document is JsonObject && document.keys.all { it == "type" || it in neutralKeys }) {
        val type = (document["type"] as? JsonPrimitive)?.content
        if (type != null && type in bareTypes) {
            return typeChecks.getOrPut(type) {
                val primitive = CompiledSchema(JsonObject(mapOf("type" to JsonPrimitive(type))))
                val check: (dynamic) -> Boolean = { primitive.check(valueToJson(it)) }
                check
            }
        }
    }
    return { compiled.check(valueToJson(it)) }
}

@JsExport
class JsCompiledValidator internal constructor(
    private val compiled: CompiledSchema,
    private val coercing: Boolean,
    document: JsonElement,
) {
    val check: (dynamic) -> Boolean = checkFor(document, compiled)

    fun errors(value: dynamic): dynamic {
        val out = js("[]")
        for (item in compiled.errors(valueToJson(value))) {
            val error = js("({})")
            error.path = item.path
            error.keyword = item.keyword
            error.message = item.message
            out.push(error)
        }
        return out
    }

    fun validate(value: dynamic): dynamic {
        val result = js("({})")
        if (check(value)) {
            result.ok = true
            result.value = value
        } else {
            result.ok = false
            result.errors = errors(value)
        }
        return result
    }

    fun convertOnly(value: dynamic): dynamic =
        graft(value, jsonToValue(compiled.convertOnly(valueToJson(value))))

    fun coerce(value: dynamic): dynamic {
        requireCoerce()
        return graft(value, jsonToValue(compiled.coerce(valueToJson(value))))
    }

    fun parse(value: dynamic): dynamic {
        requireCoerce()
        return validate(coerce(value))
    }

    private fun requireCoerce() {
        if (!coercing) error("coerce and parse require compile(schema, { coerce: true })")
    }
}

private fun stringOption(options: dynamic, name: String): String? {
    if (options == null) return null
    val value = options[name]
    return if (value == null || value === undefined) null else value as? String
}

private fun schemaMap(options: dynamic): Map<String, JsonElement> {
    val source = options?.schemas
    if (source == null || source === undefined) return emptyMap()
    val out = linkedMapOf<String, JsonElement>()
    val keys = js("Object").keys(source)
    for (index in 0 until keys.length as Int) {
        val key = keys[index] as String
        out[key] = schemaToJson(source[key])
    }
    return out
}

private fun formatOption(options: dynamic): ((String, String) -> Boolean)? {
    val formats = options?.formats
    if (formats == null || formats === undefined) return null
    return { name, value ->
        val owned = js("Object").hasOwn(formats, name) as Boolean
        val check = if (owned) formats[name] else undefined
        if (jsTypeOf(check) != "function") true else check(value) as Boolean
    }
}

private fun jsMatches(patterns: JsHeldPatterns, pattern: String, input: String): Boolean =
    patterns.matches(pattern, input)

internal fun schemaToJson(
    value: dynamic,
    pointer: String = "#",
    stack: MutableList<dynamic> = mutableListOf(),
    pointers: MutableList<String> = mutableListOf(),
): JsonElement {
    if (value === null) return JsonNull
    if (value === undefined) return JsonNull
    return when (jsTypeOf(value)) {
        "boolean" -> JsonPrimitive(value.unsafeCast<Boolean>())
        "string" -> JsonPrimitive(value.unsafeCast<String>())
        "number" -> numberLiteral(value.unsafeCast<Double>())
        "bigint" -> JsonUnquotedLiteral(js("String")(value).unsafeCast<String>() + "n")
        "undefined", "symbol", "function" -> JsonNull
        else -> schemaContainer(value, pointer, stack, pointers)
    }
}

// Schema keywords and values may be inherited. Use own data properties for any output.
private fun enumerableKeys(value: dynamic): dynamic =
    js("(function (v) { var keys = []; for (var key in v) keys.push(key); return keys; })(value)")

internal fun defineValue(target: dynamic, name: String, value: dynamic) {
    js("Object.defineProperty(target, name, {value:value, enumerable:true, configurable:true, writable:true})")
}

private fun schemaContainer(
    value: dynamic,
    pointer: String,
    stack: MutableList<dynamic>,
    pointers: MutableList<String>,
): JsonElement {
    for (index in stack.indices) {
        if (stack[index] === value) return buildJsonObject { put("\$ref", JsonPrimitive(pointers[index])) }
    }
    stack.add(value)
    pointers.add(pointer)
    try {
        return if (js("Array").isArray(value).unsafeCast<Boolean>()) {
            buildJsonArray {
                val length = value.length as Int
                for (index in 0 until length) add(schemaToJson(value[index], childPointer(pointer, index.toString()), stack, pointers))
            }
        } else {
            buildJsonObject {
                val keys = enumerableKeys(value)
                for (index in 0 until keys.length as Int) {
                    val key = keys[index] as String
                    val child = value[key]
                    if (child === undefined || jsTypeOf(child) == "function" || jsTypeOf(child) == "symbol") continue
                    // Numeric bound keywords accept TypeBox bigint bounds as JSON numbers.
                    if (key in BOUND_KEYS && jsTypeOf(child) == "bigint") {
                        put(key, JsonUnquotedLiteral(js("String")(child).unsafeCast<String>()))
                    } else {
                        put(key, schemaToJson(child, childPointer(pointer, key), stack, pointers))
                    }
                }
            }
        }
    } finally {
        stack.removeAt(stack.lastIndex)
        pointers.removeAt(pointers.lastIndex)
    }
}

private fun childPointer(parent: String, key: String): String {
    val escaped = key.replace("~", "~0").replace("/", "~1")
    return if (parent == "#") "#/$escaped" else "$parent/$escaped"
}

internal fun valueToJson(value: dynamic, stack: MutableList<dynamic> = mutableListOf()): JsonElement {
    if (value === undefined) return JsonUnquotedLiteral("undefined")
    if (value === null) return JsonNull
    if (isBytes(value)) return bytesToJson(value)
    return when (jsTypeOf(value)) {
        "boolean" -> JsonPrimitive(value.unsafeCast<Boolean>())
        "string" -> JsonPrimitive(value.unsafeCast<String>())
        "number" -> numberLiteral(value.unsafeCast<Double>())
        "bigint" -> JsonUnquotedLiteral(js("String")(value).unsafeCast<String>() + "n")
        "undefined" -> JsonUnquotedLiteral("undefined")
        "symbol", "function" -> JsonUnquotedLiteral(jsTypeOf(value))
        else -> valueContainer(value, stack)
    }
}

private fun valueContainer(value: dynamic, stack: MutableList<dynamic>): JsonElement {
    if (stack.any { it === value }) {
        js("throw new TypeError('Converting circular structure to JSON')")
        error("circular")
    }
    stack.add(value)
    try {
        return if (js("Array").isArray(value).unsafeCast<Boolean>()) {
            buildJsonArray {
                val length = value.length as Int
                for (index in 0 until length) {
                    add(if (js("Object").hasOwn(value, index.toString()) as Boolean) valueToJson(value[index], stack) else JsonUnquotedLiteral("undefined"))
                }
            }
        } else {
            buildJsonObject {
                val keys = enumerableKeys(value)
                for (index in 0 until keys.length as Int) {
                    val key = keys[index] as String
                    put(escapeValueKey(key), valueToJson(value[key], stack))
                }
            }
        }
    } finally {
        stack.removeAt(stack.lastIndex)
    }
}

private fun bytesToJson(value: dynamic): JsonObject = buildJsonObject {
    put(BYTES_TAG, JsonPrimitive("bytes"))
    put(BYTES_DATA, buildJsonArray {
        val length = value.length as Int
        for (index in 0 until length) add(JsonPrimitive((value[index] as Number).toInt()))
    })
}

private fun numberLiteral(number: Double): JsonElement = when {
    number.isNaN() -> JsonUnquotedLiteral("NaN")
    number == Double.POSITIVE_INFINITY -> JsonUnquotedLiteral("Infinity")
    number == Double.NEGATIVE_INFINITY -> JsonUnquotedLiteral("-Infinity")
    number == 0.0 -> if (1.0 / number < 0.0) JsonUnquotedLiteral("-0") else JsonPrimitive(0)
    else -> JsonPrimitive(number)
}

internal fun jsonToValue(element: JsonElement): dynamic = when (element) {
    JsonNull -> null
    is JsonArray -> {
        val out = js("[]")
        for (item in element) out.push(jsonToValue(item))
        out
    }
    is JsonObject -> if (isBytesJson(element)) bytesFromJson(element) else {
        val out = js("({})")
        for ((key, item) in element) defineValue(out, unescapeValueKey(key), jsonToValue(item))
        out
    }
    is JsonPrimitive -> primitiveToValue(element)
}

private fun primitiveToValue(element: JsonPrimitive): dynamic {
    if (element.isString) return element.content
    element.booleanOrNull?.let { return it }
    val text = element.content
    if (text == "undefined") return undefined
    if (text == "NaN") return js("Number").NaN
    if (text == "Infinity") return js("Number").POSITIVE_INFINITY
    if (text == "-Infinity") return js("Number").NEGATIVE_INFINITY
    if (text.endsWith("n") && INTEGER.matches(text.dropLast(1))) return js("BigInt")(text.dropLast(1))
    val number = text.toDoubleOrNull()
    return if (number != null) number else text
}

private fun escapeValueKey(key: String): String =
    if (key.startsWith("\u0000") || key.startsWith(KEY_ESCAPE)) KEY_ESCAPE + key else key

private fun unescapeValueKey(key: String): String =
    if (key.startsWith(KEY_ESCAPE)) key.drop(1) else key

private fun isBytesJson(element: JsonObject): Boolean =
    element.size == 2 &&
        (element[BYTES_TAG] as? JsonPrimitive)?.content == "bytes" &&
        element[BYTES_DATA] is JsonArray

private fun bytesFromJson(element: JsonObject): dynamic {
    val data = element[BYTES_DATA] as? JsonArray ?: JsonArray(emptyList())
    val values = js("[]")
    for (item in data) values.push((item as JsonPrimitive).content.toInt())
    return js("Uint8Array").from(values)
}

private fun isBytes(value: dynamic): Boolean =
    js("(function(v){ return typeof Uint8Array === 'function' && v instanceof Uint8Array; })")(value) as Boolean

private fun graft(original: dynamic, decoded: dynamic): dynamic {
    if (sameValue(original, decoded)) return original
    if (isPlainArray(original) && isPlainArray(decoded)) {
        val out = js("[]")
        val length = decoded.length as Int
        var same = (original.length as Int) == length
        for (index in 0 until length) {
            val next = graft(original[index], decoded[index])
            out.push(next)
            if (next !== original[index]) same = false
        }
        return if (same) original else out
    }
    if (isPlainObject(original) && isPlainObject(decoded)) {
        val out = js("({})")
        val keys = js("Object").keys(decoded)
        val originalKeys = js("Object").keys(original)
        var same = (keys.length as Int) == (originalKeys.length as Int)
        for (index in 0 until keys.length as Int) {
            val key = keys[index] as String
            val next = graft(original[key], decoded[key])
            defineValue(out, key, next)
            if (!(js("Object").hasOwn(original, key) as Boolean) || next !== original[key]) same = false
        }
        return if (same) original else out
    }
    return decoded
}

private fun sameValue(left: dynamic, right: dynamic): Boolean {
    if (js("Object.is")(left, right) as Boolean) return true
    if (isBytes(left) && isBytes(right)) {
        if ((left.length as Int) != (right.length as Int)) return false
        for (index in 0 until left.length as Int) if (left[index] != right[index]) return false
        return true
    }
    if (isPlainArray(left) && isPlainArray(right)) {
        if ((left.length as Int) != (right.length as Int)) return false
        for (index in 0 until left.length as Int) if (!sameValue(left[index], right[index])) return false
        return true
    }
    if (isPlainObject(left) && isPlainObject(right)) {
        val leftKeys = js("Object").keys(left)
        val rightKeys = js("Object").keys(right)
        if ((leftKeys.length as Int) != (rightKeys.length as Int)) return false
        for (index in 0 until leftKeys.length as Int) {
            val key = leftKeys[index] as String
            if (!(js("Object").hasOwn(right, key) as Boolean) || !sameValue(left[key], right[key])) return false
        }
        return true
    }
    return false
}

private fun isPlainArray(value: dynamic): Boolean =
    value != null && value !== undefined && js("Array").isArray(value).unsafeCast<Boolean>()

private fun isPlainObject(value: dynamic): Boolean =
    value != null && value !== undefined && jsTypeOf(value) == "object" &&
        !(js("Array").isArray(value).unsafeCast<Boolean>()) && !isBytes(value)
