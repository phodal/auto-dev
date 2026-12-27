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
    name: String, schema: JsonObject, arguments: JsonObject,
    index: SchemaIndex = SchemaIndex(schema), matches: (String, String) -> Boolean,
): JsonObject {
    val validator = ToolSchema(index, matches)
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

private fun JsonObject.item(index: Int, coerce: Boolean = false): JsonElement? {
    val items = this["items"]
    if (items is JsonArray) {
        // Draft-7 additionalItems is validated, but Pi does not coerce those extra items.
        return items.getOrNull(index) ?: if (coerce) null else this["additionalItems"]
    }
    return (this["prefixItems"] as? JsonArray)?.getOrNull(index) ?: items
}

private fun JsonObject.fields(key: String): List<JsonElement> = buildList {
    (this@fields["properties"] as? JsonObject)?.get(key)?.let { add(it) }
    (this@fields["patternProperties"] as? JsonObject)?.forEach { (pattern, rule) ->
        if (Regex(pattern).containsMatchIn(key)) add(rule)
    }
    if (isEmpty()) (this@fields["additionalProperties"] as? JsonObject)?.let { add(it) }
}

private const val DEFAULT_BASE = "https://json-schema.invalid/root.json"
private const val DYNAMIC_REF = "\$dynamicRef"

internal data class Resolved(val node: JsonElement, val base: String)

private fun documentOf(uri: String): String = uri.substringBefore('#')

private fun hasScheme(value: String): Boolean {
    val colon = value.indexOf(':')
    if (colon <= 0 || !value[0].isLetter()) return false
    for (i in 1 until colon) {
        val c = value[i]
        if (!(c.isLetterOrDigit() || c == '+' || c == '.' || c == '-')) return false
    }
    return true
}

private fun removeDotSegments(path: String): String {
    val absolute = path.startsWith('/')
    val out = mutableListOf<String>()
    for (part in path.split('/')) {
        when (part) {
            "", "." -> Unit
            ".." -> if (out.isNotEmpty()) out.removeAt(out.lastIndex)
            else -> out.add(part)
        }
    }
    val joined = out.joinToString("/")
    return when {
        absolute -> "/$joined"
        joined.isEmpty() -> ""
        else -> joined
    }
}

private fun mergeUri(base: String, path: String): String? {
    val schemeEnd = base.indexOf(':')
    if (schemeEnd <= 0) return null
    val scheme = base.substring(0, schemeEnd)
    var rest = base.substring(schemeEnd + 1)
    var authority = ""
    if (rest.startsWith("//")) {
        rest = rest.substring(2)
        val slash = rest.indexOf('/')
        if (slash < 0) {
            authority = rest
            rest = "/"
        } else {
            authority = rest.substring(0, slash)
            rest = rest.substring(slash)
        }
    }
    val merged = if (path.startsWith('/')) path else {
        val slash = rest.lastIndexOf('/')
        (if (slash >= 0) rest.substring(0, slash + 1) else "/") + path
    }
    val normalized = removeDotSegments(merged).ifEmpty { "/" }
    return if (authority.isNotEmpty() || base.substring(schemeEnd + 1).startsWith("//")) {
        "$scheme://$authority$normalized"
    } else {
        "$scheme:$normalized"
    }
}

// Resolve a schema reference against the current base, matching URL resolution for tool schemas.
private fun resolveUri(ref: String, base: String): String {
    if (hasScheme(ref)) return ref
    val baseDoc = documentOf(base)
    val hash = ref.indexOf('#')
    val path = if (hash >= 0) ref.substring(0, hash) else ref
    val frag = if (hash >= 0) ref.substring(hash) else ""
    if (path.isEmpty()) return baseDoc + frag
    val merged = mergeUri(baseDoc, path) ?: return if (ref.startsWith("#")) baseDoc + ref else ref
    return merged + frag
}

// Identity keys keep two equal schema objects in different $id scopes apart.
private class NodeKey(val node: JsonElement) {
    override fun equals(other: Any?) = other is NodeKey && node === other.node
    override fun hashCode() = node.hashCode()
}

internal class SchemaIndex(private val root: JsonObject) {
    private val resources = mutableMapOf<String, JsonElement>()
    private val anchors = mutableMapOf<String, JsonElement>()
    private val bases = mutableMapOf<NodeKey, String>()
    private var indexed = false

    init {
        resources[DEFAULT_BASE] = root
    }

    fun baseFor(node: JsonObject, base: String): String {
        val id = (node["\$id"] as? JsonPrimitive)?.contentOrNull ?: return base
        // Index before applying $id: the caller base may already include it.
        ensureIndexed()
        return baseOf(node) ?: documentOf(resolveUri(id, base))
    }

    // Resolve the declaration for JS-only types using the same resource scopes as validation.
    fun declaration(schema: JsonObject): JsonObject {
        var node = schema
        repeat(MAX_DEPTH) {
            val ref = (node[REF] as? JsonPrimitive)?.contentOrNull ?: return node
            ensureIndexed()
            val target = resolve(ref, baseOf(node) ?: DEFAULT_BASE) ?: return node
            node = target.node as? JsonObject ?: return node
        }
        return node
    }

    fun resolve(ref: String, base: String): Resolved? {
        ensureIndexed()
        val uri = resolveUri(ref, base)
        val doc = documentOf(uri)
        val fragment = if (uri.length > doc.length) percentDecode(uri.substring(doc.length + 1)) ?: return null else ""
        var node: JsonElement = resources[doc] ?: return null
        var nodeBase = doc
        if (fragment.isEmpty()) return Resolved(node, nodeBase).takeIf { usable(it.node) }
        if (!fragment.startsWith('/')) {
            val target = anchors["$doc#$fragment"] ?: return null
            return Resolved(target, baseOf(target) ?: doc).takeIf { usable(it.node) }
        }
        for (part in fragment.drop(1).split('/')) {
            val key = part.replace("~1", "/").replace("~0", "~")
            node = when (val parent = node) {
                is JsonObject -> parent[key]
                is JsonArray -> key.toIntOrNull()?.let { parent.getOrNull(it) }
                else -> null
            } ?: return null
            if (node is JsonObject) nodeBase = baseOf(node) ?: nodeBase
        }
        return Resolved(node, nodeBase).takeIf { usable(it.node) }
    }

    private fun usable(node: JsonElement) =
        node is JsonObject || (node is JsonPrimitive && !node.isString && node.booleanOrNull != null)

    private fun baseOf(node: JsonElement) = bases[NodeKey(node)]

    private fun ensureIndexed() {
        if (indexed) return
        indexed = true
        index(root, DEFAULT_BASE)
    }

    private fun index(node: JsonElement, base: String) {
        if (node !is JsonObject || bases.containsKey(NodeKey(node))) return
        var b = base
        (node["\$id"] as? JsonPrimitive)?.contentOrNull?.let { id ->
            val uri = resolveUri(id, b)
            b = documentOf(uri)
            resources[b] = node
            if (uri.length > b.length + 1) anchors[uri] = node
        }
        bases[NodeKey(node)] = b
        (node["\$anchor"] as? JsonPrimitive)?.contentOrNull?.let { anchors["$b#$it"] = node }
        (node["\$dynamicAnchor"] as? JsonPrimitive)?.contentOrNull?.let { anchors["$b#$it"] = node }
        for (keyword in listOf(
            "additionalProperties", "propertyNames", "contains", "not", "if", "then", "else",
            "unevaluatedProperties", "unevaluatedItems", "additionalItems", "items",
        )) index(node[keyword] ?: continue, b)
        for (keyword in listOf("properties", "patternProperties", "\$defs", "definitions", "dependentSchemas", "dependencies")) {
            (node[keyword] as? JsonObject)?.values?.forEach { index(it, b) }
        }
        for (keyword in listOf("allOf", "anyOf", "oneOf", "prefixItems", "items")) {
            (node[keyword] as? JsonArray)?.forEach { index(it, b) }
        }
    }
}

private class ToolSchema(private val index: SchemaIndex, private val matches: (String, String) -> Boolean) {
    // Two union arms can refer to the same nested schema and value. Reuse each result
    // during this validation only, otherwise a recursive union can branch exponentially.
    private data class Location(
        val reference: String, val value: JsonElement, val path: String, val depth: Int, val base: String,
    )
    private val validations = mutableMapOf<Location, List<String>>()
    private val conversions = mutableMapOf<Location, JsonElement>()
    private val walking = mutableListOf<JsonObject>()

    private fun resolve(ref: String, base: String): Resolved? = index.resolve(ref, base)

    // A reference may recur on a child, but not on the same input (including scalar array wrapping).
    private class Visit(val ref: String, val value: JsonElement, val converting: Boolean, val base: String)
    private val active = mutableListOf<Visit>()

    private inline fun <T> follow(
        ref: String, value: JsonElement, converting: Boolean, base: String, visit: (Resolved?) -> T,
    ): T? {
        if (active.any { it.ref == ref && it.base == base && it.value === value && it.converting == converting }) {
            return null
        }
        active.add(Visit(ref, value, converting, base))
        return try {
            visit(resolve(ref, base))
        } finally {
            active.removeAt(active.lastIndex)
        }
    }

    private fun <T> walk(rule: JsonObject, blocked: T, body: () -> T): T {
        if (walking.size >= MAX_DEPTH || walking.any { it === rule }) return blocked
        walking.add(rule)
        return try {
            body()
        } finally {
            walking.removeAt(walking.lastIndex)
        }
    }

    fun convert(rule: JsonElement, value: JsonElement, depth: Int = 0, base: String = DEFAULT_BASE): JsonElement {
        if (rule !is JsonObject || depth >= MAX_DEPTH) return value
        val b = index.baseFor(rule, base)
        rule[REF]?.let { ref ->
            val text = ref.jsonPrimitive.content
            val key = Location(text, value, "", depth, b)
            val converted = conversions.getOrPut(key) {
                follow(text, value, true, b) { target ->
                    if (target != null) convert(target.node, value, depth + 1, target.base) else value
                } ?: value
            }
            // Pass 2 follows $ref only; pass 3 still applies a sibling type on the same node.
            return coerceSibling(rule, converted, depth, b)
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
        if (union != null && union.none { errors(it, value, base = b).isEmpty() }) {
            for (branch in union) {
                val candidate = members(rule, convert(branch, value, depth + 1, b), depth, b)
                if (errors(rule, candidate, base = b).isEmpty()) return candidate
            }
        }
        for (branch in (rule["allOf"] as? JsonArray).orEmpty()) {
            next = convert(branch, next, depth + 1, b)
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
        return members(rule, next, depth, b)
    }

    private fun coerceSibling(rule: JsonObject, value: JsonElement, depth: Int, base: String): JsonElement {
        var next = value
        val type = rule["type"]
        val types = type.strings()
        if (value is JsonPrimitive && types.isNotEmpty() && types.none { value.matches(it) }) {
            for (target in types) {
                val converted = value.convertTo(target, type is JsonArray) ?: continue
                next = converted
                break
            }
        }
        val walkObject = next is JsonObject && types.contains("object")
        val walkArray = next is JsonArray && types.contains("array")
        return if (walkObject || walkArray) members(rule, next, depth, base) else next
    }

    private fun members(rule: JsonObject, value: JsonElement, depth: Int, base: String): JsonElement = when (value) {
        is JsonObject -> buildJsonObject {
            val required = rule["required"].strings()
            val properties = rule["properties"] as? JsonObject
            for ((key, field) in value) {
                val property = properties?.get(key)
                if (field is JsonNull && property != null && key !in required &&
                    (property as? JsonObject)?.containsKey(REF) != true &&
                    errors(property, field, base = base).isNotEmpty()) continue
                put(key, rule.fields(key).fold(field) { v, schema -> convert(schema, v, depth + 1, base) })
            }
        }
        is JsonArray -> JsonArray(value.mapIndexed { i, v ->
            rule.item(i, coerce = true)?.let { convert(it, v, depth + 1, base) } ?: v
        })
        else -> value
    }

    // Strict checks are also used to select union branches without converting a matching input.
    fun errors(
        rule: JsonElement, value: JsonElement, path: String = "", depth: Int = 0, base: String = DEFAULT_BASE,
    ): List<String> {
        val at = path.ifEmpty { "root" }
        if (depth >= MAX_DEPTH) return listOf("$at: schema nesting limit exceeded")
        if (rule == denied) return listOf("$at: no value is allowed here")
        if (rule !is JsonObject) return emptyList()
        val b = index.baseFor(rule, base)
        val types = rule["type"].strings()
        if (types.isNotEmpty() && types.none { value.matches(it) }) {
            return listOf("$at: expected ${types.joinToString(" or ")}, got ${value.kind()}")
        }

        val out = mutableListOf<String>()
        fun check(
            schema: JsonElement, child: JsonElement = value, key: String? = null, schemaBase: String = b,
        ): List<String> {
            val location = if (key == null) path else if (path.isEmpty()) key else "$path.$key"
            return errors(schema, child, location, depth + 1, schemaBase)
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
                            (rule["unevaluatedProperties"] == denied && key !in evaluatedKeys(rule, value, b)))) {
                        out += "$prefix$key: unknown field"
                    }
                    for (field in fields) out += check(field, v, key)
                    val unevaluated = rule["unevaluatedProperties"]
                    if (fields.isEmpty() && unevaluated != null && unevaluated != denied &&
                        unevaluated != JsonPrimitive(true) && key !in evaluatedKeys(rule, value, b)) {
                        out += check(unevaluated, v, key)
                    }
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
                rule["unevaluatedItems"]?.let { unevaluated ->
                    val evaluated = evaluatedItems(rule, value, b)
                    value.forEachIndexed { i, v ->
                        if (i in evaluated) return@forEachIndexed
                        val location = if (path.isEmpty()) i.toString() else "$path.$i"
                        if (unevaluated == denied) out += "$location: unexpected item"
                        else if (unevaluated != JsonPrimitive(true)) out += check(unevaluated, v, i.toString())
                    }
                }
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
                    compareBy<Int> { i -> if (value is JsonObject) declaredKeys(branches[i], value, b) else 0 }
                        .thenBy { failures[it].first().substringBefore(':').length }
                )
                out += best?.let { failures[it] } ?: listOf("$at: matches no alternative")
            }
            if (matches > 1 && keyword == "oneOf") out += "$at: matches more than one alternative"
        }
        rule[REF]?.let {
            val ref = it.jsonPrimitive.content
            out += validations.getOrPut(Location(ref, value, path, depth, b)) {
                follow(ref, value, false, b) { target ->
                    if (target == null) listOf("$at: unresolved reference $ref")
                    else check(target.node, schemaBase = target.base)
                } ?: listOf("$at: cyclic reference $ref")
            }
        }
        rule[DYNAMIC_REF]?.let {
            val ref = it.jsonPrimitive.content
            out += follow(ref, value, false, b) { target ->
                when {
                    target == null -> listOf("$at: unresolved reference $ref")
                    check(target.node, schemaBase = target.base).isEmpty() -> emptyList()
                    else -> listOf("$at: does not match the dynamically referenced schema")
                }
            } ?: listOf("$at: cyclic reference $ref")
        }
        return out
    }

    private fun declaredKeys(rule: JsonElement, value: JsonObject, base: String): Int {
        val start = rule as? JsonObject ?: return 0
        return walk(start, 0) {
            val keys = mutableSetOf<String>()
            val seen = mutableListOf<JsonObject>()
            var node: JsonObject? = start
            var nodeBase = base
            while (node != null && seen.size < MAX_DEPTH && seen.none { it === node }) {
                seen.add(node)
                (node["properties"] as? JsonObject)?.keys?.let { keys.addAll(it) }
                val ref = (node[REF] as? JsonPrimitive)?.contentOrNull ?: break
                val target = resolve(ref, index.baseFor(node, nodeBase)) ?: break
                node = target.node as? JsonObject
                nodeBase = target.base
            }
            value.keys.count { it in keys }
        }
    }

    private fun evaluatedKeys(rule: JsonObject, value: JsonObject, base: String): Set<String> = walk(rule, emptySet()) {
        if ("additionalProperties" in rule) return@walk value.keys
        val keys = mutableSetOf<String>()
        (rule["properties"] as? JsonObject)?.keys?.let { keys.addAll(it) }
        (rule["patternProperties"] as? JsonObject)?.keys?.forEach { pattern ->
            value.keys.filterTo(keys) { Regex(pattern).containsMatchIn(it) }
        }
        (rule[REF] as? JsonPrimitive)?.contentOrNull?.let { ref ->
            val target = resolve(ref, base) ?: return@let
            val node = target.node as? JsonObject ?: return@let
            keys.addAll(evaluatedKeys(node, value, target.base))
        }
        for (keyword in listOf("allOf", "anyOf", "oneOf")) {
            for (branch in (rule[keyword] as? JsonArray).orEmpty()) {
                if (branch is JsonObject && errors(branch, value, base = base).isEmpty()) {
                    keys.addAll(evaluatedKeys(branch, value, base))
                }
            }
        }
        rule["if"]?.let { condition ->
            val branch = rule[if (errors(condition, value, base = base).isEmpty()) "then" else "else"]
            if (branch is JsonObject && errors(branch, value, base = base).isEmpty()) {
                keys.addAll(evaluatedKeys(branch, value, base))
            }
        }
        for ((key, schema) in (rule["dependentSchemas"] as? JsonObject).orEmpty()) {
            if (key in value && schema is JsonObject && errors(schema, value, base = base).isEmpty()) {
                keys.addAll(evaluatedKeys(schema, value, base))
            }
        }
        keys
    }

    private fun evaluatedItems(rule: JsonObject, value: JsonArray, base: String): Set<Int> = walk(rule, emptySet()) {
        val evaluated = mutableSetOf<Int>()
        val items = rule["items"]
        val prefix = when {
            items is JsonArray -> items.size
            rule["prefixItems"] is JsonArray -> (rule["prefixItems"] as JsonArray).size
            else -> 0
        }
        if (items is JsonArray) {
            value.indices.filterTo(evaluated) { it < prefix }
            if ("additionalItems" in rule) evaluated.addAll(value.indices)
        } else if (rule["prefixItems"] is JsonArray) {
            value.indices.filterTo(evaluated) { it < prefix }
            if (items != null) evaluated.addAll(value.indices)
        } else if (items != null) {
            evaluated.addAll(value.indices)
        }
        rule["contains"]?.let { constraint ->
            value.forEachIndexed { i, item ->
                if (errors(constraint, item, base = base).isEmpty()) evaluated.add(i)
            }
        }
        (rule[REF] as? JsonPrimitive)?.contentOrNull?.let { ref ->
            val resolved = resolve(ref, base) ?: return@let
            val target = resolved.node as? JsonObject ?: return@let
            evaluated.addAll(evaluatedItems(target, value, resolved.base))
        }
        evaluated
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
