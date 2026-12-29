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
// NaN and Infinity use unquoted names. Uint8Array values carry an in-memory marker.
// Object keys stay unchanged so schema names, values, coerce and error paths agree.
private val INTEGER = Regex("-?(?:0|[1-9][0-9]*)")
private val BOUND_KEYS = setOf("minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "multipleOf")

@JsExport
fun jsCompileSchema(schema: dynamic, options: dynamic = undefined): JsCompiledValidator {
    val opts = if (options == null || options === undefined) null else options
    val draft = stringOption(opts, "draft") ?: "2020-12"
    val literals = js("new WeakMap()")
    val document = SchemaWalk(draft == "7", DEFAULT_BASE, "#", literals).convert(schema, "#", SchemaKind.SCHEMA)
    val remotes = schemaMap(opts, draft, literals)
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
    return JsCompiledValidator(compiled, opts != null && opts.coerce == true, document, literals)
}

// Cache only primitive checks. A validator must never retain another caller's schema or callbacks.
private val neutralKeys = setOf(
    "\$schema", "\$comment", "title", "description", "default", "examples", "deprecated",
    "readOnly", "writeOnly", "\$defs", "definitions", "contentEncoding", "contentMediaType",
    "minContains", "maxContains", "\$vocabulary",
)
private val bareTypes = setOf("string", "boolean", "number", "integer", "null", "array", "object", "undefined", "bigint", "bytes")
private val typeChecks = mutableMapOf<String, (dynamic) -> Boolean>()

private fun bareType(document: JsonElement): String? {
    if (document !is JsonObject || document.keys.any { it != "type" && it !in neutralKeys }) return null
    return (document["type"] as? JsonPrimitive)?.content?.takeIf { it in bareTypes }
}

// Only the outer kind can affect a bare type check or its diagnostic. Reading
// child properties here would run getters and fail on otherwise valid cycles.
private val emptyArrayValue = JsonArray(emptyList())
private val emptyObjectValue = JsonObject(emptyMap())
private val emptyBytesValue = JsonObject(mapOf(SCHEMA_BYTES_TAG to SCHEMA_BYTES_MARKER, SCHEMA_BYTES_DATA to emptyArrayValue))

private fun typeOnlyValue(value: dynamic): JsonElement = when {
    value == null || jsTypeOf(value) != "object" -> convertValue(value, null)
    isBytes(value) -> emptyBytesValue
    js("Array").isArray(value).unsafeCast<Boolean>() -> emptyArrayValue
    else -> emptyObjectValue
}

private fun checkFor(type: String?, compiled: CompiledSchema, literals: dynamic): (dynamic) -> Boolean {
    if (type == null) return { compiled.check(convertValue(it, js("new WeakMap()"), literals)) }
    return typeChecks.getOrPut(type) {
        val primitive = CompiledSchema(JsonObject(mapOf("type" to JsonPrimitive(type))))
        val check: (dynamic) -> Boolean = { primitive.check(typeOnlyValue(it)) }
        check
    }
}

@JsExport
class JsCompiledValidator internal constructor(
    private val compiled: CompiledSchema,
    private val coercing: Boolean,
    document: JsonElement,
    private val literals: dynamic,
) {
    private val type = bareType(document)
    val check: (dynamic) -> Boolean = checkFor(type, compiled, literals)

    fun errors(value: dynamic): dynamic {
        val out = js("[]")
        val input = if (type != null) typeOnlyValue(value) else convertValue(value, js("new WeakMap()"), literals)
        for (item in compiled.errors(input)) {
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
        graft(value, jsonToValue(compiled.convertOnly(valueToJson(value, literals))))

    fun coerce(value: dynamic): dynamic {
        requireCoerce()
        return graft(value, jsonToValue(compiled.coerce(valueToJson(value, literals))))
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

private fun schemaMap(options: dynamic, draft: String, literals: dynamic): Map<String, JsonElement> {
    val source = options?.schemas
    if (source == null || source === undefined) return emptyMap()
    val out = linkedMapOf<String, JsonElement>()
    val keys = js("Object").keys(source)
    for (index in 0 until keys.length as Int) {
        val key = keys[index] as String
        val base = documentOf(resolveUri(key, DEFAULT_BASE))
        out[key] = SchemaWalk(draft == "7", base, "#", literals).convert(source[key], "#", SchemaKind.SCHEMA)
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

fun schemaToJson(
    value: dynamic,
    pointer: String = "#",
    draft: String = "2020-12",
    base: String = DEFAULT_BASE,
): JsonElement {
    return SchemaWalk(draft == "7", base, pointer).convert(value, pointer, SchemaKind.SCHEMA)
}

// Schema keywords and values may be inherited. Use own data properties for any output.
private fun enumerableKeys(value: dynamic): dynamic =
    js("(function (v) { var keys = []; for (var key in v) keys.push(key); return keys; })(value)")

internal fun defineValue(target: dynamic, name: String, value: dynamic) {
    js("Object.defineProperty(target, name, {value:value, enumerable:true, configurable:true, writable:true})")
}

private val ADDRESS_KEYS = listOf("\$id", "\$anchor", "\$dynamicAnchor")
private val SCHEMA_NODE_KEYS = setOf(
    "additionalProperties", "propertyNames", "contains", "not", "if", "then", "else",
    "unevaluatedProperties", "unevaluatedItems", "additionalItems", "items",
)
private val SCHEMA_MAP_KEYS = setOf(
    "properties", "patternProperties", "\$defs", "definitions", "dependentSchemas", "dependencies",
)
private val SCHEMA_LIST_KEYS = setOf("allOf", "anyOf", "oneOf", "prefixItems", "items")

private enum class SchemaKind { SCHEMA, MAP, LIST, DATA }

private class SchemaVisit(
    val value: dynamic,
    val pointer: String,
    val resource: String,
    val resourcePointer: String,
)

// Convert a JS schema graph once per shared object. Cycles and DAG shares become
// $ref values whose paths follow the current schema resource, including nested $id.
private class SchemaWalk(
    val draft7: Boolean,
    var base: String,
    var resourcePointer: String,
    private val literals: dynamic = null,
) {
    private val stack = mutableListOf<SchemaVisit>()
    private val seen = js("new WeakMap()")

    fun convert(value: dynamic, pointer: String, kind: SchemaKind): JsonElement {
        if (value === null) return JsonNull
        if (value === undefined) return JsonNull
        return when (jsTypeOf(value)) {
            "boolean" -> JsonPrimitive(value.unsafeCast<Boolean>())
            "string" -> JsonPrimitive(value.unsafeCast<String>())
            "number" -> numberLiteral(value.unsafeCast<Double>())
            "bigint" -> JsonUnquotedLiteral(js("String")(value).unsafeCast<String>() + "n")
            "undefined", "symbol", "function" -> JsonNull
            else -> convertContainer(value, pointer, kind)
        }
    }

    private fun convertContainer(value: dynamic, pointer: String, kind: SchemaKind): JsonElement {
        if (kind == SchemaKind.DATA && literals?.has(value) == true) return literals.get(value).unsafeCast<JsonElement>()
        for (visit in stack) {
            if (visit.value === value) return autoRef(visit)
        }
        val array = js("Array").isArray(value).unsafeCast<Boolean>()
        if (!array && kind == SchemaKind.SCHEMA) {
            if (seen.has(value) as Boolean) return autoRef(seen.get(value).unsafeCast<SchemaVisit>())
        }
        val savedBase = base
        val savedResourcePointer = resourcePointer
        val node = !array && kind == SchemaKind.SCHEMA
        val id = if (node) value["\$id"] else undefined
        if (node) applySchemaId(value, id, pointer)
        val visit = SchemaVisit(value, pointer, base, resourcePointer)
        stack.add(visit)
        if (node) seen.set(value, visit)
        try {
            val result = if (array) {
                val itemKind = if (kind == SchemaKind.LIST || kind == SchemaKind.SCHEMA) SchemaKind.SCHEMA else SchemaKind.DATA
                buildJsonArray {
                    val length = value.length as Int
                    for (index in 0 until length) {
                        add(convert(value[index], childPointer(pointer, index.toString()), itemKind))
                    }
                }
            } else {
                buildJsonObject {
                    val keys = enumerableKeys(value)
                    // Pi indexes resource identifiers and anchors even when a
                    // schema builder defines them as non-enumerable properties.
                    if (node) for (key in ADDRESS_KEYS) {
                        if (keys.includes(key) != true && js("Reflect").has(value, key) == true) keys.push(key)
                    }
                    for (index in 0 until keys.length as Int) {
                        val key = keys[index] as String
                        val child = if (node && key == "\$id") id else value[key]
                        if (child === undefined || jsTypeOf(child) == "function" || jsTypeOf(child) == "symbol") continue
                        // Numeric bound keywords accept TypeBox bigint bounds as JSON numbers.
                        if (key in BOUND_KEYS && jsTypeOf(child) == "bigint") {
                            put(key, JsonUnquotedLiteral(js("String")(child).unsafeCast<String>()))
                        } else {
                            put(key, convert(child, childPointer(pointer, key), childKind(kind, key, child)))
                        }
                    }
                }
            }
            if (kind == SchemaKind.DATA) literals?.set(value, result)
            return result
        } finally {
            stack.removeAt(stack.lastIndex)
            base = savedBase
            resourcePointer = savedResourcePointer
        }
    }

    private fun applySchemaId(value: dynamic, id: dynamic, pointer: String) {
        if (draft7 && jsTypeOf(value["\$ref"]) == "string") return
        if (jsTypeOf(id) != "string") return
        val text = id.unsafeCast<String>()
        if (draft7 && text.startsWith("#")) return
        base = documentOf(resolveUri(text, base))
        resourcePointer = pointer
    }

    private fun autoRef(visit: SchemaVisit): JsonObject = schemaGraphReference(schemaAutoRef(visit, base))
}

private fun childKind(kind: SchemaKind, key: String, child: dynamic): SchemaKind = when (kind) {
    SchemaKind.DATA -> SchemaKind.DATA
    SchemaKind.LIST -> SchemaKind.SCHEMA
    SchemaKind.MAP -> if (js("Array").isArray(child).unsafeCast<Boolean>()) SchemaKind.DATA else SchemaKind.SCHEMA
    SchemaKind.SCHEMA -> when {
        key in SCHEMA_MAP_KEYS -> SchemaKind.MAP
        key == "items" && js("Array").isArray(child).unsafeCast<Boolean>() -> SchemaKind.LIST
        key in SCHEMA_LIST_KEYS || key in SCHEMA_NODE_KEYS -> SchemaKind.SCHEMA
        else -> SchemaKind.DATA
    }
}

private fun schemaAutoRef(visit: SchemaVisit, currentBase: String): String {
    val fragment = encodeUriFragment(schemaRelativeFragment(visit.resourcePointer, visit.pointer))
    if (visit.resource == currentBase) return fragment
    return if (fragment == "#") visit.resource else visit.resource + fragment
}

// URI-encode each token after JSON Pointer escaping, keeping the #/ separators.
private fun encodeUriFragment(fragment: String): String {
    if (fragment == "#" || !fragment.startsWith("#/")) return fragment
    val tokens = fragment.removePrefix("#/").split('/')
    return tokens.joinToString(separator = "/", prefix = "#/") { token ->
        try {
            js("encodeURIComponent")(token).unsafeCast<String>()
        } catch (_: dynamic) {
            // JS permits unpaired surrogates in keys, which encodeURIComponent rejects.
            token.replace("%", "%25").replace("#", "%23")
        }
    }
}

private fun schemaRelativeFragment(resourcePointer: String, pointer: String): String {
    if (pointer == resourcePointer) return "#"
    if (resourcePointer == "#") return pointer
    return if (pointer.startsWith("$resourcePointer/")) "#" + pointer.removePrefix(resourcePointer) else pointer
}

private fun childPointer(parent: String, key: String): String {
    val escaped = key.replace("~", "~0").replace("/", "~1")
    return if (parent == "#") "#/$escaped" else "$parent/$escaped"
}

fun valueToJson(value: dynamic, literals: dynamic = null): JsonElement = convertValue(value, js("new WeakMap()"), literals)

private fun convertValue(value: dynamic, seen: dynamic, literals: dynamic = null): JsonElement {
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
        else -> valueContainer(value, seen, literals)
    }
}

private fun valueContainer(value: dynamic, seen: dynamic, literals: dynamic): JsonElement {
    // A pending visit is a cycle. A completed visit is a shared, acyclic value.
    if (seen.has(value) as Boolean) {
        val cached = seen.get(value)
        if (cached == null) js("throw new TypeError('Converting circular structure to JSON')")
        return cached.unsafeCast<JsonElement>()
    }
    seen.set(value, null)
    val result = if (js("Array").isArray(value).unsafeCast<Boolean>()) {
        buildJsonArray {
            val length = value.length as Int
            for (index in 0 until length) {
                val own = js("Object").hasOwn(value, index.toString()) as Boolean
                add(if (own) convertValue(value[index], seen, literals) else JsonUnquotedLiteral("undefined"))
            }
        }
    } else {
        buildJsonObject {
            val keys = enumerableKeys(value)
            for (index in 0 until keys.length as Int) {
                val key = keys[index] as String
                put(key, convertValue(value[key], seen, literals))
            }
        }
    }
    // Pi tests reference identity before descending into objects containing NaN.
    // Reuse the literal only while its snapshot still matches the supplied data.
    val original = literals?.get(value) as? JsonElement
    val snapshot = if (original != null && original == result) original else result
    seen.set(value, snapshot)
    return snapshot
}

private fun bytesToJson(value: dynamic): JsonObject = buildJsonObject {
    put(SCHEMA_BYTES_TAG, SCHEMA_BYTES_MARKER)
    put(SCHEMA_BYTES_DATA, buildJsonArray {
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

fun jsonToValue(element: JsonElement): dynamic = jsonToValue(element, js("new Map()"))

private fun jsonToValue(element: JsonElement, memo: dynamic): dynamic = when (element) {
    JsonNull -> null
    is JsonArray -> {
        if (memo.has(element) as Boolean) return memo.get(element)
        val out = js("[]")
        memo.set(element, out)
        for (item in element) out.push(jsonToValue(item, memo))
        out
    }
    is JsonObject -> if (isBytesJson(element)) bytesFromJson(element) else {
        if (memo.has(element) as Boolean) return memo.get(element)
        val out = js("({})")
        memo.set(element, out)
        for ((key, item) in element) defineValue(out, key, jsonToValue(item, memo))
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

private fun isBytesJson(element: JsonObject): Boolean = element.isBytesValue()

private fun bytesFromJson(element: JsonObject): dynamic {
    val data = element[SCHEMA_BYTES_DATA] as? JsonArray ?: JsonArray(emptyList())
    val values = js("[]")
    for (item in data) values.push((item as JsonPrimitive).content.toInt())
    return js("Uint8Array").from(values)
}

private fun isBytes(value: dynamic): Boolean =
    js("(function(v){ return typeof Uint8Array === 'function' && v instanceof Uint8Array; })")(value) as Boolean

private fun graft(original: dynamic, decoded: dynamic): dynamic =
    graft(original, decoded, js("new WeakMap()"), js("new WeakMap()"))

private fun graft(original: dynamic, decoded: dynamic, memo: dynamic, equalMemo: dynamic): dynamic {
    if ((isPlainArray(original) || isPlainObject(original)) &&
        (isPlainArray(decoded) || isPlainObject(decoded))) {
        var rights = memo.get(original)
        if (rights == undefined) {
            rights = js("new WeakMap()")
            memo.set(original, rights)
        }
        if (rights.has(decoded) as Boolean) return rights.get(decoded)
        if (sameValue(original, decoded, equalMemo)) {
            rights.set(decoded, original)
            return original
        }
        val pending = if (isPlainArray(decoded)) js("[]") else js("({})")
        rights.set(decoded, pending)
        val result = graftContainer(original, decoded, pending, memo, equalMemo)
        rights.set(decoded, result)
        return result
    }
    if (sameValue(original, decoded, equalMemo)) return original
    return decoded
}

private fun graftContainer(original: dynamic, decoded: dynamic, out: dynamic, memo: dynamic, equalMemo: dynamic): dynamic {
    if (isPlainArray(original) && isPlainArray(decoded)) {
        val length = decoded.length as Int
        var same = (original.length as Int) == length
        for (index in 0 until length) {
            val next = graft(original[index], decoded[index], memo, equalMemo)
            out.push(next)
            if (next !== original[index]) same = false
        }
        return if (same) original else out
    }
    if (isPlainObject(original) && isPlainObject(decoded)) {
        val keys = js("Object").keys(decoded)
        val originalKeys = js("Object").keys(original)
        var same = (keys.length as Int) == (originalKeys.length as Int)
        for (index in 0 until keys.length as Int) {
            val key = keys[index] as String
            val next = graft(original[key], decoded[key], memo, equalMemo)
            defineValue(out, key, next)
            if (!(js("Object").hasOwn(original, key) as Boolean) || next !== original[key]) same = false
        }
        return if (same) original else out
    }
    return decoded
}

private fun sameValue(left: dynamic, right: dynamic): Boolean {
    return sameValue(left, right, js("new WeakMap()"))
}

private fun sameValue(left: dynamic, right: dynamic, memo: dynamic): Boolean {
    if (js("Object.is")(left, right) as Boolean) return true
    if (isBytes(left) && isBytes(right)) {
        if ((left.length as Int) != (right.length as Int)) return false
        for (index in 0 until left.length as Int) if (left[index] != right[index]) return false
        return true
    }
    if (isPlainArray(left) && isPlainArray(right)) {
        if ((left.length as Int) != (right.length as Int)) return false
        var rights = memo.get(left)
        if (rights != undefined && rights.has(right) as Boolean) return rights.get(right) as Boolean
        if (rights == undefined) {
            rights = js("new WeakMap()")
            memo.set(left, rights)
        }
        val pairMemo: dynamic = rights
        pairMemo.set(right, true)
        for (index in 0 until left.length as Int) if (!sameValue(left[index], right[index], memo)) {
            pairMemo.set(right, false)
            return false
        }
        return true
    }
    if (isPlainObject(left) && isPlainObject(right)) {
        val leftKeys = js("Object").keys(left)
        val rightKeys = js("Object").keys(right)
        if ((leftKeys.length as Int) != (rightKeys.length as Int)) return false
        var rights = memo.get(left)
        if (rights != undefined && rights.has(right) as Boolean) return rights.get(right) as Boolean
        if (rights == undefined) {
            rights = js("new WeakMap()")
            memo.set(left, rights)
        }
        val pairMemo: dynamic = rights
        pairMemo.set(right, true)
        for (index in 0 until leftKeys.length as Int) {
            val key = leftKeys[index] as String
            if (!(js("Object").hasOwn(right, key) as Boolean) || !sameValue(left[key], right[key], memo)) {
                pairMemo.set(right, false)
                return false
            }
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
