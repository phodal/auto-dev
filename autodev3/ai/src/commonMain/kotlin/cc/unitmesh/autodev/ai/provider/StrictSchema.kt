package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.objects
import cc.unitmesh.autodev.ai.string
import kotlinx.serialization.json.*

private val unsupported = setOf(
    "\$ref", "\$defs", "definitions", "allOf", "oneOf", "patternProperties", "dependentSchemas",
    "dependencies", "unevaluatedProperties", "propertyNames", "contains", "prefixItems", "not", "if", "then", "else"
)

private fun JsonObject.allows(type: String): Boolean =
    this["type"] == JsonPrimitive(type) || (this["type"] as? JsonArray)?.contains(JsonPrimitive(type)) == true

private fun JsonObject.nullable(): Boolean = allows("null") || this["const"] == JsonNull ||
    (this["enum"] as? JsonArray)?.contains(JsonNull) == true || objects("anyOf").any { it.nullable() }

/** Project only for the provider. The original schema remains authoritative for local arguments. */
fun makeStrictJsonSchema(
    schema: JsonObject, reject: (String, JsonElement) -> Boolean = { _, _ -> false },
): JsonObject {
    fun visit(value: JsonElement, depth: Int): JsonObject {
        require(depth < 128) { "Schema nesting limit exceeded" }
        require(value is JsonObject) { "boolean schemas are unsupported" }
        for ((key, field) in value) {
            require(key !in unsupported) { "$key schemas are unsupported" }
            require(!reject(key, field)) { "$key: $field is unsupported" }
        }
        require("type" in value || "anyOf" in value || "enum" in value) { "schemas without a type are unsupported" }
        val output = value.toMutableMap()
        value["anyOf"]?.let { variants ->
            require(variants is JsonArray && variants.isNotEmpty()) { "anyOf must contain at least one schema" }
            output["anyOf"] = JsonArray(variants.map { variant ->
                require(variant !is JsonObject || !(variant.allows("object") || variant.allows("array") ||
                    "properties" in variant || "items" in variant)) { "object and array unions are unsupported" }
                visit(variant, depth + 1)
            })
        }
        value["items"]?.let {
            require(it !is JsonArray) { "tuple schemas are unsupported" }
            output["items"] = visit(it, depth + 1)
        }
        if (value.string("type") != "object") {
            require("properties" !in value) { "properties require type object" }
            return JsonObject(output)
        }
        require("additionalProperties" !in value || value["additionalProperties"] == JsonPrimitive(false)) {
            "schema-valued or true additionalProperties is unsupported"
        }
        val props = value["properties"] ?: JsonObject(emptyMap())
        require(props is JsonObject) { "object properties must be a schema map" }
        val keys = value["required"] ?: JsonArray(emptyList())
        require(keys is JsonArray && keys.all { it is JsonPrimitive && it.isString }) { "object required must be a string array" }
        val required = keys.map { it.jsonPrimitive.content }.toSet()
        require(props.keys.containsAll(required)) { "required contains an unknown property" }
        if ("properties" in value) output["properties"] = JsonObject(props.mapValues { (name, raw) ->
            val property = visit(raw, depth + 1)
            if (name in required || property.nullable()) property else buildJsonObject {
                putJsonArray("anyOf") { add(property); addJsonObject { put("type", "null") } }
            }
        })
        output["required"] = JsonArray(props.keys.map(::JsonPrimitive))
        output["additionalProperties"] = JsonPrimitive(false)
        return JsonObject(output)
    }
    return visit(schema, 0).also { require(it.string("type") == "object") { "root schema must have type object" } }
}

internal fun JsonObject.strictParameters(supported: Boolean): JsonObject? {
    val config = this["constrainedSampling"] as? JsonObject ?: return null
    require(config.string("type") == "json_schema") { "Chat completions requires JSON-schema tools" }
    val required = config.string("strict") == "require"
    if (!supported) {
        require(!required) { "Required strict tools are not supported by this model" }
        return null
    }
    return try {
        makeStrictJsonSchema(getValue("parameters").jsonObject)
    } catch (error: IllegalArgumentException) {
        if (required) throw error
        null
    }
}
