package cc.unitmesh.autodev.schema

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.truncate
import kotlin.math.ulp

@OptIn(ExperimentalSerializationApi::class)
private val pretty = Json {
    prettyPrint = true
    prettyPrintIndent = "  "
}

/** Prepare a separate tool argument object, leaving the transcript unchanged. */
fun validateToolArguments(name: String, schema: JsonObject, arguments: JsonObject): JsonObject =
    validateWithPattern(name, schema, arguments) { regex, input -> Regex(regex).containsMatchIn(input) }

internal fun validateWithPattern(
    name: String, schema: JsonObject, arguments: JsonObject, matches: (String, String) -> Boolean,
): JsonObject {
    val validator = ToolSchema(schema, matches)
    val result = validator.convert(schema, arguments)
    val errors = validator.errors(schema, result)
    if (errors.isEmpty() && result is JsonObject) return result
    val details = errors.ifEmpty { listOf("root: expected object, got ${result.kind()}") }
    throw IllegalArgumentException(
        "Validation failed for tool \"$name\":\n  - " + details.joinToString("\n  - ") +
            "\n\nReceived arguments:\n" + pretty.encodeToString(JsonObject.serializer(), arguments)
    )
}

private const val REF = "\$ref"
private const val MAX_DEPTH = 96
private val denied = JsonPrimitive(false)
private val decimal = Regex("""[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?""")

private fun JsonElement?.strings(): List<String> = when (this) {
    is JsonPrimitive -> listOf(content)
    is JsonArray -> mapNotNull { (it as? JsonPrimitive)?.content }
    else -> emptyList()
}

private fun JsonElement.number() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull

private fun JsonElement.kind(): String = when {
    this is JsonObject -> "object"
    this is JsonArray -> "array"
    this is JsonNull -> "null"
    jsonPrimitive.isString -> "string"
    jsonPrimitive.booleanOrNull != null -> "boolean"
    number()?.rem(1.0) == 0.0 -> "integer"
    else -> "number"
}

private fun JsonElement.matches(type: String): Boolean {
    val actual = kind()
    return actual == type || (type == "number" && actual == "integer") ||
        (type == "undefined" && this == JsonNull) ||
        (type == "bigint" && this is JsonPrimitive && !isString && integer.matches(content))
}

private val integer = Regex("-?(?:0|[1-9][0-9]*)")

@OptIn(ExperimentalSerializationApi::class)
private fun JsonPrimitive.bigInteger(): JsonPrimitive? {
    val text = content.trim().removeSuffix("n")
    if (integer.matches(text)) return JsonUnquotedLiteral(text)
    val value = convertTo("integer") ?: return null
    return value.takeIf { integer.matches(it.content) }
}

private fun numeric(text: String): Double? {
    val base = when (text.take(2).lowercase()) {
        "0x" -> 16
        "0o" -> 8
        "0b" -> 2
        else -> return text.takeIf(decimal::matches)?.toDoubleOrNull()?.takeIf { it.isFinite() }
    }
    return text.drop(2).toLongOrNull(base)?.toDouble()
}

private fun JsonElement.same(other: JsonElement): Boolean =
    this == other || (number() != null && number() == other.number())

// A type array uses narrower conversions than a single TypeBox type.
private fun JsonPrimitive.convertTo(type: String, multi: Boolean = false): JsonPrimitive? {
    if (matches(type)) return this
    val token = if (multi) content else content.lowercase()
    return when (type) {
        "bigint" -> bigInteger()
        "string" -> JsonPrimitive(if (multi && this is JsonNull) "" else content)
        "number", "integer" -> {
            val n = when {
                this is JsonNull -> 0.0
                token == "true" && (!multi || !isString) -> 1.0
                token == "false" && (!multi || !isString) -> 0.0
                content.isBlank() -> if (multi) return null else 0.0
                else -> numeric(content.trim()) ?: return null
            }
            if (multi && type == "integer" && truncate(n) != n) return null
            val value = if (type == "integer") truncate(n) else n
            if (value.toLong().toDouble() == value) JsonPrimitive(value.toLong()) else JsonPrimitive(value)
        }
        "boolean" -> when {
            this is JsonNull || number() == 0.0 || token == "false" || (!multi && token == "0") -> JsonPrimitive(false)
            number() == 1.0 || token == "true" || (!multi && token == "1") -> JsonPrimitive(true)
            else -> null
        }
        "null" -> if (content == "" || number() == 0.0 || (!isString && content == "false") ||
            (!multi && token in listOf("null", "undefined", "0"))) JsonNull else null
        else -> null
    }
}

private fun JsonObject.item(index: Int): JsonElement? {
    val items = this["items"]
    if (items is JsonArray) return items.getOrNull(index) ?: this["additionalItems"]
    return (this["prefixItems"] as? JsonArray)?.getOrNull(index) ?: items
}

private fun JsonObject.fields(key: String): List<JsonElement> = buildList {
    (this@fields["properties"] as? JsonObject)?.get(key)?.let { add(it) }
    (this@fields["patternProperties"] as? JsonObject)?.forEach { (pattern, rule) ->
        if (Regex(pattern).containsMatchIn(key)) add(rule)
    }
    if (isEmpty()) (this@fields["additionalProperties"] as? JsonObject)?.let { add(it) }
}

private class ToolSchema(private val root: JsonObject, private val matches: (String, String) -> Boolean) {
    // Two union arms can refer to the same nested schema and value. Reuse each result
    // during this validation only, otherwise a recursive union can branch exponentially.
    private data class Location(val reference: String, val value: JsonElement, val path: String, val depth: Int)
    private val validations = mutableMapOf<Location, List<String>>()
    private val conversions = mutableMapOf<Location, JsonElement>()

    private val definitions by lazy {
        val ids = mutableMapOf<String, JsonObject>()
        fun index(node: JsonObject) {
            (node["\$id"] as? JsonPrimitive)?.contentOrNull?.let { ids[it] = node }
            for (keyword in listOf("\$defs", "definitions", "properties", "patternProperties", "dependentSchemas")) {
                (node[keyword] as? JsonObject)?.values?.filterIsInstance<JsonObject>()?.forEach(::index)
            }
            for (keyword in listOf("allOf", "anyOf", "oneOf", "items", "prefixItems", "additionalProperties", "not", "if", "then", "else")) {
                when (val child = node[keyword]) {
                    is JsonArray -> child.filterIsInstance<JsonObject>().forEach(::index)
                    is JsonObject -> index(child)
                    else -> Unit
                }
            }
        }
        index(root)
        ids
    }

    private fun resolve(ref: String): JsonElement? {
        val resource = ref.substringBefore('#')
        var node: JsonElement = if (resource.isEmpty()) root else definitions[resource] ?: return null
        val pointer = percentDecode(ref.substringAfter('#', "")) ?: return null
        if (pointer.isEmpty()) return node
        if (!pointer.startsWith('/')) return null
        for (part in pointer.drop(1).split('/')) {
            val key = part.replace("~1", "/").replace("~0", "~")
            node = when (val parent = node) {
                is JsonObject -> parent[key]
                is JsonArray -> key.toIntOrNull()?.let { parent.getOrNull(it) }
                else -> null
            } ?: return null
        }
        return node.takeIf { it is JsonObject || (it is JsonPrimitive && !it.isString && it.booleanOrNull != null) }
    }

    // A reference may recur on a child, but not on the same input (including scalar array wrapping).
    private class Visit(val ref: String, val value: JsonElement, val converting: Boolean)
    private val active = mutableListOf<Visit>()

    private inline fun <T> follow(ref: String, value: JsonElement, converting: Boolean, visit: (JsonElement?) -> T): T? {
        if (active.any { it.ref == ref && it.value === value && it.converting == converting }) return null
        active.add(Visit(ref, value, converting))
        return try {
            visit(resolve(ref))
        } finally {
            active.removeAt(active.lastIndex)
        }
    }

    fun convert(rule: JsonElement, value: JsonElement, depth: Int = 0): JsonElement {
        if (rule !is JsonObject || depth >= MAX_DEPTH) return value
        rule[REF]?.let { ref ->
            val text = ref.jsonPrimitive.content
            val key = Location(text, value, "", depth)
            return conversions.getOrPut(key) {
                follow(text, value, true) {
                    if (it != null) convert(it, value, depth + 1) else value
                } ?: value
            }
        }
        val literals = rule["const"]?.let { listOf(it) } ?: (rule["enum"] as? JsonArray)
        if (literals != null && value is JsonPrimitive) {
            if (literals.any { it.same(value) }) return value
            if (value is JsonNull && JsonPrimitive("") in literals) return JsonPrimitive("")
            for (literal in literals) {
                val type = if (literal.kind() == "integer") "number" else literal.kind()
                if (type != "null" && value.convertTo(type)?.same(literal) == true) return literal
            }
        }

        var next = value
        val union = (rule["anyOf"] ?: rule["oneOf"]) as? JsonArray
        if (union != null && union.none { errors(it, value).isEmpty() }) {
            for (branch in union) {
                val candidate = members(rule, convert(branch, value, depth + 1), depth)
                if (errors(rule, candidate).isEmpty()) return candidate
            }
        }
        for (branch in (rule["allOf"] as? JsonArray).orEmpty()) {
            next = convert(branch, next, depth + 1)
        }
        val type = rule["type"]
        if (next is JsonPrimitive) {
            val types = type.strings()
            if (types.none { next.matches(it) }) {
                for (target in types) next.convertTo(target, type is JsonArray)?.let { return it }
            }
        }
        if (next !is JsonArray && (type == JsonPrimitive("array") || (type == null && "items" in rule)) &&
            rule["items"] !is JsonArray && "prefixItems" !in rule && union == null) {
            next = JsonArray(listOf(next))
        }
        return members(rule, next, depth)
    }

    private fun members(rule: JsonObject, value: JsonElement, depth: Int): JsonElement = when (value) {
        is JsonObject -> buildJsonObject {
            val required = rule["required"].strings()
            val properties = rule["properties"] as? JsonObject
            for ((key, field) in value) {
                val property = properties?.get(key)
                if (field is JsonNull && property != null && key !in required &&
                    (property as? JsonObject)?.containsKey(REF) != true && errors(property, field).isNotEmpty()) continue
                put(key, rule.fields(key).fold(field) { v, schema -> convert(schema, v, depth + 1) })
            }
        }
        is JsonArray -> JsonArray(value.mapIndexed { i, v -> rule.item(i)?.let { convert(it, v, depth + 1) } ?: v })
        else -> value
    }

    // Strict checks are also used to select union branches without converting a matching input.
    fun errors(rule: JsonElement, value: JsonElement, path: String = "", depth: Int = 0): List<String> {
        val at = path.ifEmpty { "root" }
        if (depth >= MAX_DEPTH) return listOf("$at: schema nesting limit exceeded")
        if (rule == denied) return listOf("$at: no value is allowed here")
        if (rule !is JsonObject) return emptyList()
        val types = rule["type"].strings()
        if (types.isNotEmpty() && types.none { value.matches(it) }) {
            return listOf("$at: expected ${types.joinToString(" or ")}, got ${value.kind()}")
        }

        val out = mutableListOf<String>()
        fun check(schema: JsonElement, child: JsonElement = value, key: String? = null): List<String> {
            val location = if (key == null) path else if (path.isEmpty()) key else "$path.$key"
            return errors(schema, child, location, depth + 1)
        }
        fun size(n: Int, keyword: String, unit: String) {
            rule["min$keyword"]?.number()?.let { if (n < it) out += "$at: expected at least ${it.toInt()} $unit" }
            rule["max$keyword"]?.number()?.let { if (n > it) out += "$at: expected at most ${it.toInt()} $unit" }
        }
        rule["const"]?.let { if (!value.same(it)) out += "$at: expected $it" }
        (rule["enum"] as? JsonArray)?.let { values ->
            if (values.none(value::same)) {
                val limit = 20
                val options = if (values.size <= limit) values.toString() else
                    JsonArray(values.take(limit)).toString().dropLast(1) + ", ... and ${values.size - limit} more]"
                out += "$at: expected one of $options"
            }
        }
        when (value) {
            is JsonObject -> {
                val prefix = if (path.isEmpty()) "" else "$path."
                for (key in rule["required"].strings()) if (key !in value) out += "$prefix$key: missing"
                for ((key, v) in value) {
                    rule["propertyNames"]?.let {
                        if (check(it, JsonPrimitive(key)).isNotEmpty()) out += "$prefix$key: invalid property name"
                    }
                    val fields = rule.fields(key)
                    if (fields.isEmpty() && (rule["additionalProperties"] == denied ||
                            (rule["unevaluatedProperties"] == denied && !declaredInComposition(rule, key, value)))) {
                        out += "$prefix$key: unknown field"
                    }
                    for (field in fields) out += check(field, v, key)
                }
                for (keyword in listOf("dependencies", "dependentRequired", "dependentSchemas")) {
                    for ((key, dependency) in (rule[keyword] as? JsonObject).orEmpty()) {
                        if (key !in value) continue
                        if (dependency is JsonArray) {
                            for (required in dependency.strings()) if (required !in value) {
                                out += "$prefix$required: required when $key is present"
                            }
                        } else out += check(dependency)
                    }
                }
                size(value.size, "Properties", "properties")
            }
            is JsonArray -> {
                value.forEachIndexed { i, v -> rule.item(i)?.let { out += check(it, v, i.toString()) } }
                rule["contains"]?.let { constraint ->
                    val min = rule["minContains"]?.number()?.toInt() ?: 1
                    val max = rule["maxContains"]?.number()?.toInt()
                    val count = value.count { check(constraint, it).isEmpty() }
                    if (count < min || (max != null && count > max)) {
                        val message = when {
                            max == null -> "at least $min matching " + if (min == 1) "item" else "items"
                            min == 0 -> "at most $max matching " + if (max == 1) "item" else "items"
                            else -> "between $min and $max matching items"
                        }
                        out += "$at: expected $message"
                    }
                }
                size(value.size, "Items", "items")
                if (rule["uniqueItems"] == JsonPrimitive(true) && value.toSet().size != value.size)
                    out += "$at: expected unique items"
            }
            is JsonPrimitive -> if (value.isString) {
                val text = value.content
                rule["format"]?.jsonPrimitive?.content?.let {
                    if (!matchesFormat(it, text)) out += "$at: expected format $it"
                }
                size(text.count { !it.isLowSurrogate() }, "Length", "characters")
                rule["pattern"]?.jsonPrimitive?.content?.let {
                    if (!matches(it, text)) out += "$at: expected to match $it"
                }
            } else value.number()?.let { number ->
                fun bound(key: String, op: String, accepts: (Double) -> Boolean) {
                    rule[key]?.number()?.let { if (!accepts(it)) out += "$at: expected $op ${rule[key]}" }
                }
                bound("minimum", ">=") { number >= it }
                bound("maximum", "<=") { number <= it }
                bound("exclusiveMinimum", ">") { number > it }
                bound("exclusiveMaximum", "<") { number < it }
                bound("multipleOf", "a multiple of") {
                    val quotient = number / it
                    it > 0 && quotient.isFinite() && abs(quotient - round(quotient)) <= quotient.ulp
                }
            }
        }
        for (branch in (rule["allOf"] as? JsonArray).orEmpty()) out += check(branch)
        rule["not"]?.let { if (check(it).isEmpty()) out += "$at: matches a disallowed schema" }
        rule["if"]?.let { condition ->
            rule[if (check(condition).isEmpty()) "then" else "else"]?.let { out += check(it) }
        }
        for (keyword in listOf("anyOf", "oneOf")) {
            val branches = rule[keyword] as? JsonArray ?: continue
            val failures = branches.map { check(it) }
            val matches = failures.count { it.isEmpty() }
            if (matches == 0) {
                val best = branches.indices.maxWithOrNull(
                    compareBy<Int> { i -> if (value is JsonObject) declaredKeys(branches[i], value) else 0 }
                        .thenBy { failures[it].first().substringBefore(':').length }
                )
                out += best?.let { failures[it] } ?: listOf("$at: matches no alternative")
            }
            if (matches > 1 && keyword == "oneOf") out += "$at: matches more than one alternative"
        }
        rule[REF]?.let {
            val ref = it.jsonPrimitive.content
            out += validations.getOrPut(Location(ref, value, path, depth)) {
                follow(ref, value, false) { target ->
                    if (target == null) listOf("$at: unresolved reference $ref") else check(target)
                } ?: listOf("$at: cyclic reference $ref")
            }
        }
        return out
    }

    private fun declaredKeys(rule: JsonElement, value: JsonObject): Int {
        val node = rule as? JsonObject ?: return 0
        val target = (node[REF] as? JsonPrimitive)?.let { resolve(it.content) as? JsonObject } ?: node
        val properties = target["properties"] as? JsonObject ?: return 0
        return value.keys.count { it in properties }
    }

    private fun declaredInComposition(rule: JsonObject, key: String, value: JsonObject): Boolean {
        if ("additionalProperties" in rule) return true
        return listOf("allOf", "oneOf", "anyOf").any { keyword ->
            (rule[keyword] as? JsonArray).orEmpty().any { branch ->
                branch is JsonObject && branch.fields(key).isNotEmpty() && errors(branch, value).isEmpty()
            }
        }
    }
}

private fun percentDecode(text: String): String? {
    if ('%' !in text) return text
    val input = text.encodeToByteArray()
    val output = ByteArray(input.size)
    var index = 0
    var count = 0
    while (index < input.size) {
        val c = input[index++]
        if (c != '%'.code.toByte()) output[count++] = c
        else {
            if (index + 2 > input.size) return null
            val high = input[index++].toInt().toChar().digitToIntOrNull(16) ?: return null
            val low = input[index++].toInt().toChar().digitToIntOrNull(16) ?: return null
            output[count++] = (high * 16 + low).toByte()
        }
    }
    return output.decodeToString(0, count)
}
