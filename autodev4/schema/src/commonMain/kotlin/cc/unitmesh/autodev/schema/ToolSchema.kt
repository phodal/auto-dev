package cc.unitmesh.autodev.schema

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*

@OptIn(ExperimentalSerializationApi::class)
private val pretty = Json {
    prettyPrint = true
    prettyPrintIndent = "  "
}

private fun snapshotArguments(value: JsonElement): JsonElement = when (value) {
    is JsonArray -> JsonArray(value.map(::snapshotArguments))
    is JsonObject -> JsonObject(value.mapValues { snapshotArguments(it.value) })
    is JsonPrimitive -> value
}

/** Prepare a separate tool argument object, leaving the transcript unchanged. */
fun validateToolArguments(
    name: String, schema: JsonObject, arguments: JsonElement, diagnostic: ((JsonElement) -> String)? = null,
): JsonObject = validateWithPattern(name, schema, arguments, diagnostic) { regex, input ->
    Regex(regex).containsMatchIn(input)
}

internal fun validateWithPattern(
    name: String, schema: JsonObject, arguments: JsonElement,
    diagnostic: ((JsonElement) -> String)? = null, matches: (String, String) -> Boolean,
): JsonObject {
    val validator = ToolSchema(SchemaIndex(schema), matches)
    val result = validator.convert(schema, snapshotArguments(arguments))
    val errors = validator.errors(schema, result)
    if (errors.isEmpty() && result is JsonObject) return result
    val details = errors.ifEmpty { listOf("root: expected object, got ${result.kind()}") }
    val received = diagnostic?.invoke(arguments) ?: pretty.encodeToString(JsonElement.serializer(), arguments)
    throw IllegalArgumentException(
        "Validation failed for tool \"$name\":\n  - " + details.joinToString("\n  - ") +
            "\n\nReceived arguments:\n$received"
    )
}

private const val REF = "\$ref"
// Only references emitted by the graph walker carry this identity. Equal JSON
// from a user document must keep the normal semantics of an explicit $ref.
private val graphMarker = JsonPrimitive("shared schema reference")
internal fun schemaGraphReference(uri: String): JsonObject =
    JsonObject(mapOf(REF to JsonPrimitive(uri), "\$comment" to graphMarker))

private fun JsonObject.isGraphReference() = this["\$comment"] === graphMarker

// A recursive value can enter an object, a union and a reference per path segment.
private const val MAX_DEPTH = 192
private val denied = JsonPrimitive(false)
private val allowed = JsonPrimitive(true)

private fun JsonElement?.strings(): List<String> = when (this) {
    is JsonPrimitive -> listOf(content)
    is JsonArray -> mapNotNull { (it as? JsonPrimitive)?.content }
    else -> emptyList()
}

private fun JsonElement.number() =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it.isFinite() }

private fun JsonElement.kind(): String = when {
    isUndefinedValue() -> "undefined"
    bigIntText() != null -> "bigint"
    isBytesValue() -> "bytes"
    nonFiniteName() != null -> nonFiniteName()!!
    this is JsonObject -> "object"
    this is JsonArray -> "array"
    this is JsonNull -> "null"
    jsonPrimitive.isString -> "string"
    jsonPrimitive.booleanOrNull != null -> "boolean"
    number()?.rem(1.0) == 0.0 -> "integer"
    number() != null -> "number"
    else -> "number"
}

private fun JsonElement.matches(type: String): Boolean = when (type) {
    "undefined" -> isUndefinedValue()
    "bigint" -> bigIntText() != null
    "bytes" -> isBytesValue()
    "object" -> this is JsonObject && !isBytesValue()
    "array" -> this is JsonArray
    "null" -> this is JsonNull
    "string" -> this is JsonPrimitive && jsonPrimitive.isString
    "boolean" -> this is JsonPrimitive && !jsonPrimitive.isString && jsonPrimitive.booleanOrNull != null
    "integer" -> number()?.rem(1.0) == 0.0
    "number" -> number() != null
    else -> false
}

private fun JsonElement.same(other: JsonElement): Boolean {
    if (nonFiniteName() == "NaN") return false
    if (this === other) return true
    if (this is JsonArray && other is JsonArray) {
        return size == other.size && indices.all { this[it].same(other[it]) }
    }
    if (this is JsonObject && other is JsonObject) {
        // Pi compares Uint8Array by its enumerable indices, never by our marker keys.
        val leftBytes = isBytesValue()
        val rightBytes = other.isBytesValue()
        if (leftBytes != rightBytes) {
            val data = (if (leftBytes) this else other).getValue(SCHEMA_BYTES_DATA) as JsonArray
            val obj = if (leftBytes) other else this
            return obj.size == data.size && data.indices.all { i -> obj[i.toString()]?.same(data[i]) == true }
        }
        return keys == other.keys && keys.all { getValue(it).same(other.getValue(it)) }
    }
    if (this == other) return true
    val left = number()
    val right = other.number()
    if (left != null && right != null) return left == right
    return false
}

private fun JsonArray.matchesEnum(value: JsonElement): Boolean {
    if (value.nonFiniteName() != "NaN") return any(value::same)
    // Pi scans up to eight primitive entries with ===. Its Set path uses SameValueZero.
    return (size > 8 || any { it !is JsonPrimitive }) && any { it.nonFiniteName() == "NaN" }
}

// JSON.stringify normalizes special numbers in diagnostics without changing the checked value.
private fun JsonElement.diagnosticLiteral(): JsonElement = when (this) {
    is JsonArray -> JsonArray(map { it.diagnosticLiteral() })
    is JsonObject -> JsonObject(mapValues { it.value.diagnosticLiteral() })
    is JsonPrimitive -> when {
        nonFiniteName() != null -> JsonNull
        !isString && content == "-0" -> JsonPrimitive(0)
        else -> this
    }
}

private fun JsonElement.schemaBoolean(): Boolean? =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

private fun JsonElement.isSchema(): Boolean = this is JsonObject || schemaBoolean() != null

internal const val DEFAULT_BASE = "https://json-schema.invalid/root.json"
private const val DYNAMIC_REF = "\$dynamicRef"

internal data class Resolved(val node: JsonElement, val base: String)

internal fun documentOf(uri: String): String = uri.substringBefore('#')

private fun hasScheme(value: String): Boolean {
    val colon = value.indexOf(':')
    if (colon <= 0 || !value[0].isLetter()) return false
    for (i in 1 until colon) {
        val c = value[i]
        if (!(c.isLetterOrDigit() || c == '+' || c == '.' || c == '-')) return false
    }
    return true
}

// RFC 3986 remove_dot_segments: keep a trailing slash so a directory $id stays a collection.
private fun removeDotSegments(path: String): String {
    var input = path
    val out = StringBuilder()
    while (input.isNotEmpty()) {
        when {
            input.startsWith("../") -> input = input.substring(3)
            input.startsWith("./") -> input = input.substring(2)
            input.startsWith("/./") -> input = "/" + input.substring(3)
            input == "/." -> input = "/"
            input.startsWith("/../") -> {
                input = "/" + input.substring(4)
                val slash = out.lastIndexOf("/")
                out.setLength(if (slash >= 0) slash else 0)
            }
            input == "/.." -> {
                input = "/"
                val slash = out.lastIndexOf("/")
                out.setLength(if (slash >= 0) slash else 0)
            }
            input == "." || input == ".." -> input = ""
            else -> {
                val start = if (input.startsWith("/")) 1 else 0
                val next = input.indexOf('/', start)
                if (next < 0) {
                    out.append(input)
                    input = ""
                } else {
                    out.append(input.substring(0, next))
                    input = input.substring(next)
                }
            }
        }
    }
    return out.toString()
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
internal fun resolveUri(ref: String, base: String): String {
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

internal class SchemaIndex(
    private val root: JsonElement,
    extras: Map<String, JsonElement> = emptyMap(),
    private val draft7: Boolean = false,
) {
    private val resources = mutableMapOf<String, JsonElement>()
    private val anchors = mutableMapOf<String, JsonElement>()
    private val dynamicAnchors = mutableMapOf<String, JsonElement>()
    private val bases = mutableMapOf<NodeKey, String>()
    private val registry = extras.mapKeys { documentOf(resolveUri(it.key, DEFAULT_BASE)) }
    private var indexed = false

    init {
        resources[DEFAULT_BASE] = root
    }

    fun baseFor(node: JsonObject, base: String): String {
        ensureIndexed()
        baseOf(node)?.let { return it }
        if (draft7 && node[REF] is JsonPrimitive) return base
        val id = (node["\$id"] as? JsonPrimitive)?.contentOrNull ?: return base
        if (draft7 && id.startsWith("#")) return base
        // Index before applying $id: the caller base may already include it.
        return documentOf(resolveUri(id, base))
    }

    fun resolve(ref: String, base: String): Resolved? {
        ensureIndexed()
        val uri = resolveUri(ref, base)
        val doc = documentOf(uri)
        val fragment = if (uri.length > doc.length) percentDecode(uri.substring(doc.length + 1)) ?: return null else ""
        var node: JsonElement = resource(doc) ?: return null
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

    fun isResource(node: JsonElement, base: String): Boolean {
        ensureIndexed()
        if (resources[base] === node) return true
        // A $ref may land below the resource root; that resource still belongs on the dynamic scope.
        return node is JsonObject && baseOf(node) == base && base in resources
    }

    fun dynamicAnchor(base: String, name: String): Resolved? {
        ensureIndexed()
        val target = dynamicAnchors["$base#$name"] ?: return null
        return Resolved(target, baseOf(target) ?: base)
    }

    fun ensureIndexed() {
        if (indexed) return
        indexed = true
        index(root, DEFAULT_BASE)
        for ((uri, schema) in registry) {
            if (uri !in resources) resources[uri] = schema
            index(schema, uri)
        }
    }

    private fun resource(doc: String): JsonElement? {
        resources[doc]?.let { return it }
        val schema = registry[doc] ?: return null
        resources[doc] = schema
        index(schema, doc)
        return schema
    }

    private fun usable(node: JsonElement) = node.isSchema()

    private fun baseOf(node: JsonElement) = bases[NodeKey(node)]

    private fun index(node: JsonElement, base: String) {
        if (node !is JsonObject || bases.containsKey(NodeKey(node))) return
        var b = base
        val refOnly = draft7 && (node[REF] as? JsonPrimitive)?.isString == true
        (node["\$id"] as? JsonPrimitive)?.contentOrNull?.let { id ->
            if (!refOnly) {
                if (draft7 && id.startsWith("#")) anchors[documentOf(b) + id] = node
                else {
                    val uri = resolveUri(id, b)
                    b = documentOf(uri)
                    resources[b] = node
                    if (uri.length > b.length + 1) anchors[uri] = node
                }
            }
        }
        bases[NodeKey(node)] = b
        if (refOnly) return
        if (!draft7) {
            (node["\$anchor"] as? JsonPrimitive)?.contentOrNull?.let { anchors["$b#$it"] = node }
            (node["\$dynamicAnchor"] as? JsonPrimitive)?.contentOrNull?.let {
                anchors["$b#$it"] = node
                dynamicAnchors["$b#$it"] = node
            }
        }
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

internal class ToolSchema(
    private val index: SchemaIndex,
    private val matches: (String, String) -> Boolean,
    private val draft7: Boolean = false,
    private val format: ((String, String) -> Boolean)? = { name, value -> matchesFormat(name, value) },
    private val toolMode: Boolean = true,
) {
    // Two union arms can refer to the same nested schema and value. Reuse each result
    // during this validation only, otherwise a recursive union can branch exponentially.
    // The same $ref can resolve a $dynamicRef differently under two callers, so the
    // memo key keeps the effective dynamic scope. Cycle detection stays on the
    // reference itself: a growing scope would miss a mutual revisit and recurse.
    private class InputIdentity(private val value: JsonElement) {
        override fun equals(other: Any?): Boolean = other is InputIdentity && value === other.value
        override fun hashCode(): Int = identityHash(value)
    }
    private data class Location(
        val reference: String, val value: InputIdentity, val path: String, val depth: Int, val base: String,
        val scope: List<String>,
    )
    private val validations = mutableMapOf<Location, List<SchemaViolation>>()
    private val walking = mutableListOf<Pair<JsonObject, JsonElement>>()
    private val scope = mutableListOf<String>()
    private var rootSchema: JsonElement = JsonObject(emptyMap())
    private var rejectUnresolved = true

    private fun resolve(ref: String, base: String): Resolved? = index.resolve(ref, base)

    // First occurrence of each resource is the scope $dynamicRef actually reads.
    // Later duplicate pushes of the same URI do not change that binding.
    private fun dynamicScope(): List<String> = scope.distinct()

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

    private fun <T> walk(rule: JsonObject, value: JsonElement, blocked: T, body: () -> T): T {
        if (walking.size >= MAX_DEPTH || walking.any { it.first === rule && it.second === value }) return blocked
        walking.add(rule to value)
        return try {
            body()
        } finally {
            walking.removeAt(walking.lastIndex)
        }
    }

    /** Only indexes are shared. Nested format callbacks must not reset an outer walk. */
    fun evaluation(): ToolSchema = ToolSchema(index, matches, draft7, format, toolMode).also {
        it.rootSchema = rootSchema
        it.rejectUnresolved = rejectUnresolved
    }

    fun prepare(schema: JsonElement, throwUnresolved: Boolean) {
        rootSchema = schema
        rejectUnresolved = !throwUnresolved
        index.ensureIndexed()
        assertSchema(schema, DEFAULT_BASE, throwUnresolved)
    }

    fun convertOnly(value: JsonElement, rule: JsonElement = rootSchema): JsonElement {
        val converter = SchemaConverter(index, matches) { node, candidate ->
            validate(node, candidate).isEmpty()
        }
        return converter.convertOnly(rule, value)
    }

    fun convertRoot(value: JsonElement): JsonElement {
        walking.clear()
        active.clear()
        scope.clear()
        return convert(rootSchema, value)
    }

    fun violations(value: JsonElement): List<SchemaViolation> {
        validations.clear()
        walking.clear()
        active.clear()
        scope.clear()
        return validate(rootSchema, value)
    }

    private fun assertSchema(node: JsonElement, base: String, throwUnresolved: Boolean) {
        if (node.schemaBoolean() != null) return
        if (node !is JsonObject) {
            throw IllegalArgumentException("A schema must be an object or a boolean, got $node")
        }
        val b = index.baseFor(node, base)
        val refOnly = draft7 && (node[REF] as? JsonPrimitive)?.isString == true
        fun need(child: JsonElement?) {
            if (child != null) assertSchema(child, b, throwUnresolved)
        }
        fun needRef(keyword: String) {
            val ref = (node[keyword] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return
            if (resolve(ref, b) == null && throwUnresolved) {
                throw IllegalArgumentException("Unresolved \$ref $ref")
            }
        }
        needRef(REF)
        if (!draft7) needRef(DYNAMIC_REF)
        if (refOnly) return
        for (keyword in listOf(
            "additionalProperties", "propertyNames", "contains", "not", "if", "then", "else",
            "unevaluatedProperties", "unevaluatedItems", "additionalItems",
        )) need(node[keyword])
        when (val items = node["items"]) {
            is JsonArray -> items.forEach { assertSchema(it, b, throwUnresolved) }
            else -> need(items)
        }
        for (keyword in listOf("properties", "patternProperties", "\$defs", "definitions", "dependentSchemas")) {
            (node[keyword] as? JsonObject)?.values?.forEach { assertSchema(it, b, throwUnresolved) }
        }
        (node["dependencies"] as? JsonObject)?.values?.forEach { dep ->
            if (dep is JsonObject || dep.schemaBoolean() != null) assertSchema(dep, b, throwUnresolved)
        }
        for (keyword in listOf("allOf", "anyOf", "oneOf", "prefixItems")) {
            (node[keyword] as? JsonArray)?.forEach { assertSchema(it, b, throwUnresolved) }
        }
    }

    private fun JsonObject.item(index: Int, coerce: Boolean = false): JsonElement? {
        val items = this["items"]
        if (items is JsonArray) {
            // Draft-7 additionalItems is validated, but Pi does not coerce those extra items.
            return items.getOrNull(index) ?: if (coerce) null else this["additionalItems"]
        }
        if (!draft7) (this["prefixItems"] as? JsonArray)?.getOrNull(index)?.let { return it }
        return items
    }

    private fun JsonObject.fields(key: String): List<JsonElement> = buildList {
        (this@fields["properties"] as? JsonObject)?.get(key)?.let { add(it) }
        (this@fields["patternProperties"] as? JsonObject)?.forEach { (pattern, rule) ->
            if (matches(pattern, key)) add(rule)
        }
        if (isEmpty()) (this@fields["additionalProperties"] as? JsonObject)?.let { add(it) }
    }

    private fun patternDeclared(rule: JsonObject, key: String): Boolean {
        (rule["patternProperties"] as? JsonObject)?.keys?.forEach { pattern ->
            if (matches(pattern, key)) return true
        }
        return false
    }

    private enum class Pass { DropOptionalNulls, CoerceTypes }

    // Only value conversion follows explicit references. Graph aliases represent inline schemas.
    fun convert(rule: JsonElement, value: JsonElement): JsonElement {
        val stripped = transform(rule, value, Pass.DropOptionalNulls)
        val converted = convertOnly(stripped, rule)
        return transform(rule, converted, Pass.CoerceTypes)
    }

    private fun graphTarget(node: JsonObject, base: String): Resolved? =
        if (node.isGraphReference()) resolve(node.getValue(REF).jsonPrimitive.content, base) else null

    private fun declaredRef(property: JsonElement, base: String): Boolean {
        if (property !is JsonObject || REF !in property) return false
        val original = graphTarget(property, base)?.node ?: property
        return original is JsonObject && REF in original
    }

    private fun transform(
        rule: JsonElement, input: JsonElement, pass: Pass, depth: Int = 0, base: String = DEFAULT_BASE,
    ): JsonElement {
        if (rule !is JsonObject || depth >= MAX_DEPTH) return input
        val b = index.baseFor(rule, base)
        graphTarget(rule, b)?.let { return transform(it.node, input, pass, depth + 1, it.base) }
        fun visit(child: JsonElement, value: JsonElement) = transform(child, value, pass, depth + 1, b)
        fun accepts(child: JsonElement, value: JsonElement) = validate(child, value, base = b).isEmpty()
        val stripping = pass == Pass.DropOptionalNulls
        var next = input
        val types = rule["type"].strings()
        if (!stripping) {
            for (member in (rule["allOf"] as? JsonArray).orEmpty()) next = visit(member, next)
            for (key in listOf("anyOf", "oneOf")) {
                val branches = rule[key] as? JsonArray ?: continue
                if (branches.any { accepts(it, next) }) continue
                for (branch in branches) {
                    val candidate = visit(branch, next)
                    if (accepts(branch, candidate)) {
                        next = candidate
                        break
                    }
                }
            }
            val scalar = next as? JsonPrimitive
            if (scalar != null && types.none { scalar.matches(it) }) {
                for (target in types) {
                    val coerced = coercePrimitive(scalar, target) ?: continue
                    next = coerced
                    break
                }
            }
        }
        if (next is JsonArray && (stripping || "array" in types)) {
            return mapItems(next) { item, i ->
                rule.item(i, coerce = true)?.let { visit(it, item) } ?: item
            }
        }
        if (next !is JsonObject || (!stripping && "object" !in types) || next.isBytesValue()) return next
        val obj = next
        val properties = rule["properties"] as? JsonObject
        val required = rule["required"].strings()
        var out: MutableMap<String, JsonElement>? = null
        for ((key, original) in obj) {
            val property = properties?.get(key)
            if (stripping && original == JsonNull && property != null && key !in required &&
                !declaredRef(property, b) && !accepts(property, original)) {
                if (out == null) out = obj.toMutableMap()
                out.remove(key)
                continue
            }
            val result = rule.fields(key).fold(original) { current, child -> visit(child, current) }
            if (result !== original) {
                if (out == null) out = obj.toMutableMap()
                out[key] = result
            }
        }
        return if (out == null) obj else JsonObject(out)
    }

    // Strict checks are also used to select union branches without converting a matching input.
    fun errors(
        rule: JsonElement, value: JsonElement, path: String = "", depth: Int = 0, base: String = DEFAULT_BASE,
    ): List<String> = validate(rule, value, pointerOf(path), depth, base).map { legacy(it) }

    private fun pointerOf(path: String): String {
        if (path.isEmpty() || path.startsWith("/")) return path
        return path.split('.').joinToString("") { "/" + it.replace("~", "~0").replace("/", "~1") }
    }

    private fun dotted(path: String): String {
        if (path.isEmpty()) return "root"
        return path.drop(1).split('/').joinToString(".") { it.replace("~1", "/").replace("~0", "~") }
    }

    private fun legacy(error: SchemaViolation): String {
        val message = if (error.keyword == "not") "matches a disallowed schema" else error.message
        return "${dotted(error.path)}: $message"
    }

    private fun childPath(path: String, key: String) = path + "/" + key.replace("~", "~0").replace("/", "~1")

    private fun validate(
        rule: JsonElement, value: JsonElement, path: String = "", depth: Int = 0, base: String = DEFAULT_BASE,
    ): List<SchemaViolation> {
        if (depth >= MAX_DEPTH) {
            return listOf(SchemaViolation(path, "schema", "schema nesting limit exceeded"))
        }
        rule.schemaBoolean()?.let { allowedSchema ->
            return if (allowedSchema) emptyList()
            else listOf(SchemaViolation(path, "false", "no value is allowed here"))
        }
        if (rule == denied) return listOf(SchemaViolation(path, "false", "no value is allowed here"))
        if (rule !is JsonObject) return emptyList()
        val b = index.baseFor(rule, base)
        val pushed = index.isResource(rule, b)
        if (pushed) scope.add(b)
        try {
            return validateObject(rule, value, path, depth, b)
        } finally {
            if (pushed) scope.removeAt(scope.lastIndex)
        }
    }

    private fun validateObject(
        rule: JsonObject, value: JsonElement, path: String, depth: Int, b: String,
    ): List<SchemaViolation> {
        val out = mutableListOf<SchemaViolation>()
        fun push(keyword: String, message: String, at: String = path) {
            out += SchemaViolation(at, keyword, message)
        }
        fun check(
            schema: JsonElement, child: JsonElement = value, key: String? = null, schemaBase: String = b,
        ): List<SchemaViolation> {
            val location = if (key == null) path else childPath(path, key)
            return validate(schema, child, location, depth + 1, schemaBase)
        }
        if (draft7 && (rule[REF] as? JsonPrimitive)?.isString == true) {
            out += followRef(rule[REF]!!.jsonPrimitive.content, value, path, depth, b, check = { schema, schemaBase ->
                check(schema, schemaBase = schemaBase)
            })
            return out
        }
        val types = rule["type"].strings()
        if (types.isNotEmpty() && types.none { value.matches(it) }) {
            return listOf(SchemaViolation(path, "type", "expected ${types.joinToString(" or ")}, got ${value.kind()}"))
        }
        fun size(n: Int, keyword: String, unit: String) {
            rule["min$keyword"]?.number()?.let {
                if (n < it) push("min$keyword", "expected at least ${it.toInt()} $unit")
            }
            rule["max$keyword"]?.number()?.let {
                if (n > it) push("max$keyword", "expected at most ${it.toInt()} $unit")
            }
        }
        (rule["enum"] as? JsonArray)?.let { values ->
            if (!values.matchesEnum(value)) {
                val limit = 20
                val listed = JsonArray(values.take(limit)).diagnosticLiteral().toString()
                val options = if (values.size <= limit) listed else
                    listed.dropLast(1) + ", ... and ${values.size - limit} more]"
                push("enum", "expected one of $options")
            }
        }
        rule["const"]?.let { if (!value.same(it)) push("const", "expected ${it.diagnosticLiteral()}") }
        when (value) {
            is JsonObject -> if (value.isBytesValue()) {
                // Type arrays use the generic schema diagnostic for byte-length failures.
                if ("bytes" in types) {
                    val length = value.bytesLength()
                    if (rule["type"] is JsonArray) {
                        if (length < (rule["minLength"]?.number() ?: 0.0) ||
                            length > (rule["maxLength"]?.number() ?: Double.POSITIVE_INFINITY)
                        ) push("schema", "invalid")
                    } else {
                        size(length, "Length", "bytes")
                    }
                }
            } else {
                val required = rule["required"].strings()
                val properties = rule["properties"] as? JsonObject
                for (key in required) {
                    val field = value[key]
                    val accepted = field != null && field.isUndefinedValue() &&
                        properties?.containsKey(key) == true &&
                        validate(properties.getValue(key), undefinedValue(), childPath(path, key), depth + 1, b).isEmpty()
                    if (key !in value || (field != null && field.isUndefinedValue() && !accepted)) {
                        push("required", "missing", childPath(path, key))
                    }
                }
                for ((key, v) in value) {
                    rule["propertyNames"]?.let {
                        if (check(it, JsonPrimitive(key)).isNotEmpty()) {
                            push("propertyNames", "invalid property name", childPath(path, key))
                        }
                    }
                    val declared = properties?.containsKey(key) == true || patternDeclared(rule, key)
                    if (v.isUndefinedValue() && declared) {
                        if (key in required && properties?.containsKey(key) == true &&
                            validate(properties.getValue(key), undefinedValue(), childPath(path, key), depth + 1, b).isEmpty()
                        ) {
                            for (field in rule.fields(key)) out += check(field, v, key)
                        }
                        continue
                    }
                    val fields = rule.fields(key)
                    val unevaluated = if (draft7) null else rule["unevaluatedProperties"]
                    if (fields.isEmpty() && (rule["additionalProperties"] == denied ||
                            (unevaluated == denied && key !in evaluatedKeys(rule, value, b)))) {
                        val keyword = if (rule["additionalProperties"] == denied) "additionalProperties"
                        else "unevaluatedProperties"
                        push(keyword, "unknown field", childPath(path, key))
                    }
                    for (field in fields) out += check(field, v, key)
                    if (fields.isEmpty() && unevaluated != null && unevaluated != denied &&
                        unevaluated != allowed && key !in evaluatedKeys(rule, value, b)
                    ) {
                        out += check(unevaluated, v, key)
                    }
                }
                val dependent = mutableListOf<Pair<String, JsonElement>>()
                if (!draft7) {
                    (rule["dependentRequired"] as? JsonObject)?.forEach { dependent += it.key to it.value }
                    (rule["dependentSchemas"] as? JsonObject)?.forEach { dependent += it.key to it.value }
                }
                (rule["dependencies"] as? JsonObject)?.forEach { dependent += it.key to it.value }
                for ((key, dependency) in dependent) {
                    if (key !in value) continue
                    if (dependency is JsonArray) {
                        for (required in dependency.strings()) if (required !in value) {
                            push("dependentRequired", "required when $key is present", childPath(path, required))
                        }
                    } else if (dependency.isSchema()) out += check(dependency)
                }
                size(value.size, "Properties", "properties")
            }
            is JsonArray -> {
                value.forEachIndexed { i, v -> rule.item(i)?.let { out += check(it, v, i.toString()) } }
                val unevaluatedItems = if (draft7) null else rule["unevaluatedItems"]
                unevaluatedItems?.let { unevaluated ->
                    val evaluated = evaluatedItems(rule, value, b)
                    value.forEachIndexed { i, v ->
                        if (i in evaluated) return@forEachIndexed
                        if (unevaluated == denied) {
                            push("unevaluatedItems", "unexpected item", childPath(path, i.toString()))
                        } else if (unevaluated != allowed) out += check(unevaluated, v, i.toString())
                    }
                }
                rule["contains"]?.let { constraint ->
                    val min = if (draft7) 1 else rule["minContains"]?.number()?.toInt() ?: 1
                    val max = if (draft7) null else rule["maxContains"]?.number()?.toInt()
                    val count = value.count { check(constraint, it).isEmpty() }
                    if (count < min || (max != null && count > max)) {
                        val message = when {
                            max == null -> "expected at least $min matching " + if (min == 1) "item" else "items"
                            min == 0 -> "expected at most $max matching " + if (max == 1) "item" else "items"
                            else -> "expected between $min and $max matching items"
                        }
                        push("contains", message)
                    }
                }
                size(value.size, "Items", "items")
                if (rule["uniqueItems"] == allowed && !unique(value)) push("uniqueItems", "expected unique items")
            }
            is JsonPrimitive -> if (value.isString) {
                val text = value.content
                format?.let { checkFormat ->
                    rule["format"]?.jsonPrimitive?.content?.let {
                        if (!checkFormat(it, text)) push("format", "expected format $it")
                    }
                }
                size(codePointLength(text), "Length", "characters")
                rule["pattern"]?.jsonPrimitive?.content?.let {
                    if (!matches(it, text)) push("pattern", "expected to match $it")
                }
            } else value.bigIntText()?.let { digits ->
                fun bound(key: String, op: String, accepts: (Int) -> Boolean) {
                    val limit = rule[key] ?: return
                    val compared = compareIntegerToBound(digits, limit) ?: return
                    if (!accepts(compared)) push(key, "expected $op $limit")
                }
                bound("minimum", ">=") { it >= 0 }
                bound("maximum", "<=") { it <= 0 }
                bound("exclusiveMinimum", ">") { it > 0 }
                bound("exclusiveMaximum", "<") { it < 0 }
                rule["multipleOf"]?.let { divisor ->
                    if (!bigintMultipleOf(digits, divisor)) push("multipleOf", "expected a multiple of $divisor")
                }
            } ?: value.doubleOrNull?.let { number ->
                var bounded = false
                fun bound(key: String, op: String, fails: (Double) -> Boolean) {
                    rule[key]?.number()?.let {
                        bounded = true
                        if (fails(it)) push(key, "expected $op ${rule[key]}")
                    }
                }
                bound("minimum", ">=") { number < it }
                bound("maximum", "<=") { number > it }
                bound("exclusiveMinimum", ">") { number <= it }
                bound("exclusiveMaximum", "<") { number >= it }
                bound("multipleOf", "a multiple of") { !number.isFinite() || !isMultipleOf(number, it) }
                if (bounded && !number.isFinite() && out.isEmpty()) push("schema", "invalid")
            }
        }
        for (branch in (rule["allOf"] as? JsonArray).orEmpty()) out += check(branch)
        rule["not"]?.let { if (check(it).isEmpty()) push("not", "must not match the schema in not") }
        rule["if"]?.let { condition ->
            rule[if (check(condition).isEmpty()) "then" else "else"]?.let { out += check(it) }
        }
        for (keyword in listOf("anyOf", "oneOf")) {
            val branches = rule[keyword] as? JsonArray ?: continue
            val failures = branches.map { check(it) }
            val matched = failures.count { it.isEmpty() }
            if (matched == 0) {
                val tag = if (toolMode) null else tagOf(branches, b)
                if (tag != null && value is JsonObject) {
                    val actual = value[tag.first]
                    val selected = if (actual == null) -1 else tag.second.indexOfFirst { it.same(actual) }
                    if (selected < 0) {
                        push(keyword, "expected one of ${JsonArray(tag.second)}", childPath(path, tag.first))
                    } else out += failures[selected]
                } else {
                    val best = branches.indices.maxWithOrNull(
                        compareBy<Int> { i -> if (value is JsonObject) declaredKeys(branches[i], value, b) else 0 }
                            .thenBy { if (toolMode) dotted(failures[it].first().path).length else failures[it].first().path.length }
                    )
                    out += best?.let { failures[it] } ?: listOf(SchemaViolation(path, keyword, "matches no alternative"))
                }
            }
            if (matched > 1 && keyword == "oneOf") push("oneOf", "matches more than one alternative")
        }
        rule[REF]?.let {
            val ref = it.jsonPrimitive.content
            out += validations.getOrPut(Location(ref, InputIdentity(value), path, depth, b, dynamicScope())) {
                followRef(ref, value, path, depth, b) { schema, schemaBase -> check(schema, schemaBase = schemaBase) }
            }
        }
        if (!draft7) rule[DYNAMIC_REF]?.let {
            val ref = it.jsonPrimitive.content
            out += follow(ref, value, false, b) { _ ->
                val target = dynamicTarget(ref, b)
                when {
                    target == null && rejectUnresolved ->
                        listOf(SchemaViolation(path, "\$dynamicRef", "unresolved reference $ref"))
                    target == null -> listOf(SchemaViolation(path, "false", "no value is allowed here"))
                    check(target.node, schemaBase = target.base).isEmpty() -> emptyList()
                    else -> listOf(
                        SchemaViolation(path, "\$dynamicRef", "does not match the dynamically referenced schema"),
                    )
                }
            } ?: listOf(SchemaViolation(path, "\$dynamicRef", "cyclic reference $ref"))
        }
        return out
    }

    private fun followRef(
        ref: String, value: JsonElement, path: String, depth: Int, base: String,
        check: (JsonElement, String) -> List<SchemaViolation>,
    ): List<SchemaViolation> = follow(ref, value, false, base) { target ->
        when {
            target == null && rejectUnresolved ->
                listOf(SchemaViolation(path, "\$ref", "unresolved reference $ref"))
            target == null -> listOf(SchemaViolation(path, "false", "no value is allowed here"))
            else -> check(target.node, target.base)
        }
    } ?: listOf(SchemaViolation(path, "\$ref", "cyclic reference $ref"))

    private fun dynamicTarget(ref: String, base: String): Resolved? {
        val initial = resolve(ref, base) ?: return null
        val uri = resolveUri(ref, base)
        val name = if (uri.length > documentOf(uri).length) uri.substring(documentOf(uri).length + 1) else ""
        val anchored = ((initial.node as? JsonObject)?.get("\$dynamicAnchor") as? JsonPrimitive)?.contentOrNull == name
        if (name.isEmpty() || name.startsWith("/") || !anchored) return initial
        // Dynamic references prefer the outermost resource that redeclares the anchor.
        for (resource in scope) {
            index.dynamicAnchor(resource, name)?.let { return it }
        }
        return initial
    }

    private fun tagOf(branches: JsonArray, base: String): Pair<String, List<JsonElement>>? {
        val resolved = branches.map { branch ->
            val node = branch as? JsonObject ?: return null
            val ref = (node[REF] as? JsonPrimitive)?.contentOrNull
            if (ref != null && (node.size == 1 || node.isGraphReference())) {
                resolve(ref, index.baseFor(node, base))?.node ?: return null
            } else node
        }
        val first = (resolved.firstOrNull() as? JsonObject)?.get("properties") as? JsonObject ?: return null
        for (key in first.keys) {
            val values = resolved.map { schema ->
                val tag = ((schema as? JsonObject)?.get("properties") as? JsonObject)?.get(key) as? JsonObject
                tag?.get("const")
            }
            if (values.all { it != null && (it !is JsonObject && it !is JsonArray) } && values.toSet().size == values.size) {
                return key to values.map { it!! }
            }
        }
        return null
    }

    private fun unique(value: JsonArray): Boolean {
        for (i in 1 until value.size) for (j in 0 until i) if (value[i].same(value[j])) return false
        return true
    }

    private fun declaredKeys(rule: JsonElement, value: JsonObject, base: String): Int {
        val start = rule as? JsonObject ?: return 0
        return walk(start, value, 0) {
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

    private class Evaluated {
        val keys = mutableSetOf<String>()
        var allKeys = false
        val items = mutableSetOf<Int>()
        var allItems = false
    }

    private fun evaluatedKeys(rule: JsonObject, value: JsonObject, base: String): Set<String> {
        val seen = Evaluated()
        collectEvaluated(rule, value, base, seen, nested = false)
        return if (seen.allKeys) value.keys else seen.keys
    }

    private fun evaluatedItems(rule: JsonObject, value: JsonArray, base: String): Set<Int> {
        val seen = Evaluated()
        collectEvaluated(rule, value, base, seen, nested = false)
        return if (seen.allItems) value.indices.toSet() else seen.items
    }

    // Collect annotations that unevaluated* may see. Nested schemas contribute only when they succeed.
    private fun collectEvaluated(
        schema: JsonElement, value: JsonElement, base: String, seen: Evaluated, nested: Boolean,
    ) {
        if (schema.schemaBoolean() != null || schema !is JsonObject) return
        val b = index.baseFor(schema, base)
        if (walking.any { it.first === schema && it.second === value } || walking.size >= MAX_DEPTH) {
            collectLocal(schema, value, b, seen)
            return
        }
        val pushed = nested && index.isResource(schema, b)
        walking.add(schema to value)
        if (pushed) scope.add(b)
        try {
            collectLocal(schema, value, b, seen)
            (schema[REF] as? JsonPrimitive)?.contentOrNull?.let { ref ->
                resolve(ref, b)?.let { collectEvaluated(it.node, value, it.base, seen, nested = true) }
            }
            if (!draft7) (schema[DYNAMIC_REF] as? JsonPrimitive)?.contentOrNull?.let { ref ->
                dynamicTarget(ref, b)?.let { collectEvaluated(it.node, value, it.base, seen, nested = true) }
            }
            for (keyword in listOf("allOf", "anyOf", "oneOf")) {
                for (branch in (schema[keyword] as? JsonArray).orEmpty()) {
                    // A failing required branch rejects the parent. Only alternatives need a new check.
                    if (keyword == "allOf" || validate(branch, value, base = b).isEmpty()) {
                        collectEvaluated(branch, value, b, seen, nested = true)
                    }
                }
            }
            schema["if"]?.let { condition ->
                if (validate(condition, value, base = b).isEmpty()) {
                    collectEvaluated(condition, value, b, seen, nested = true)
                    schema["then"]?.let { collectEvaluated(it, value, b, seen, nested = true) }
                } else schema["else"]?.let { collectEvaluated(it, value, b, seen, nested = true) }
            }
            if (value is JsonObject) {
                (schema["dependentSchemas"] as? JsonObject)?.forEach { (key, child) ->
                    if (key in value) collectEvaluated(child, value, b, seen, nested = true)
                }
            }
            if (nested) {
                if (value is JsonObject && schema["unevaluatedProperties"] != null) seen.allKeys = true
                if (value is JsonArray && schema["unevaluatedItems"] != null) seen.allItems = true
            }
        } finally {
            if (pushed) scope.removeAt(scope.lastIndex)
            walking.removeAt(walking.lastIndex)
        }
    }

    private fun collectLocal(rule: JsonObject, value: JsonElement, base: String, seen: Evaluated) {
        when (value) {
            is JsonPrimitive -> Unit
            is JsonObject -> {
                if ("additionalProperties" in rule) seen.allKeys = true
                else {
                    (rule["properties"] as? JsonObject)?.keys?.let { seen.keys.addAll(it) }
                    (rule["patternProperties"] as? JsonObject)?.keys?.forEach { pattern ->
                        value.keys.filterTo(seen.keys) { matches(pattern, it) }
                    }
                }
            }
            is JsonArray -> {
                val items = rule["items"]
                val prefix = when {
                    items is JsonArray -> items.size
                    !draft7 && rule["prefixItems"] is JsonArray -> (rule["prefixItems"] as JsonArray).size
                    else -> 0
                }
                if (items is JsonArray) {
                    value.indices.filterTo(seen.items) { it < prefix }
                    if ("additionalItems" in rule) seen.allItems = true
                } else if (!draft7 && rule["prefixItems"] is JsonArray) {
                    value.indices.filterTo(seen.items) { it < prefix }
                    if (items != null) seen.allItems = true
                } else if (items != null) seen.allItems = true
                rule["contains"]?.let { constraint ->
                    value.forEachIndexed { i, item ->
                        if (validate(constraint, item, base = base).isEmpty()) seen.items.add(i)
                    }
                }
            }
        }
    }
}

private fun percentDecode(text: String): String? {
    if ('%' !in text) return text
    // Decode only escaped byte runs. Re-encoding the entire fragment loses
    // unpaired UTF-16 code units from property names supplied by JS.
    val bytes = ByteArray(text.length / 3)
    val result = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        if (text[i] != '%') {
            result.append(text[i++])
            continue
        }
        var count = 0
        while (i < text.length && text[i] == '%') {
            if (i + 2 >= text.length) return null
            val high = text[i + 1].digitToIntOrNull(16) ?: return null
            val low = text[i + 2].digitToIntOrNull(16) ?: return null
            bytes[count++] = (high * 16 + low).toByte()
            i += 3
        }
        try {
            result.append(bytes.decodeToString(0, count, throwOnInvalidSequence = true))
        } catch (_: CharacterCodingException) {
            return null
        }
    }
    return result.toString()
}
