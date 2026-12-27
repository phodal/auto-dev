package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.string
import kotlinx.serialization.json.*

private val unsupportedKeywords = setOf(
    "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "multipleOf", "maxItems",
    "uniqueItems", "minContains", "maxContains", "minProperties", "maxProperties"
)
private val stringFormats = setOf("date-time", "time", "date", "duration", "email", "hostname", "uri", "ipv4", "ipv6", "uuid")

private fun strictSchema(tool: JsonObject, schema: JsonObject, supported: Boolean): JsonObject? {
    val sampling = tool["constrainedSampling"] as? JsonObject ?: return null
    require(sampling.string("type") == "json_schema")
    val required = sampling.string("strict") == "require"
    if (!supported) {
        require(!required)
        return null
    }
    return try {
        makeStrictJsonSchema(schema) { key, value ->
            when (key) {
                "minItems" -> value != JsonPrimitive(0) && value != JsonPrimitive(1)
                "format" -> (value as? JsonPrimitive)?.content !in stringFormats
                else -> key in unsupportedKeywords
            }
        }
    } catch (e: IllegalArgumentException) {
        if (required) throw e
        null
    }
}

internal fun anthropicTool(tool: JsonObject, compat: JsonObject, cache: JsonObject? = null) = buildJsonObject {
    val original = tool.getValue("parameters").jsonObject
    val strict = strictSchema(tool, original, compat.enabled("supportsStrictTools"))
    val schema = strict ?: original
    put("name", tool.getValue("name"))
    put("description", tool.getValue("description"))
    if (compat.enabled("supportsEagerToolInputStreaming", true)) put("eager_input_streaming", true)
    if (strict != null) put("strict", true)
    putJsonObject("input_schema") {
        if (strict != null) strict.forEach { (key, value) -> put(key, value) }
        put("type", "object")
        put("properties", schema["properties"] ?: JsonObject(emptyMap()))
        put("required", schema["required"] ?: JsonArray(emptyList()))
        for (key in listOf("additionalProperties", "\$schema", "\$defs", "definitions")) {
            schema[key]?.let { put(key, it) }
        }
    }
    if (cache != null) put("cache_control", cache)
}

// The inline tools protocol requires an active tool and a deferred one in the cached prefix.
internal val deferredPlaceholder = buildJsonObject {
    put("name", "__pi_deferred_placeholder__")
    put("description", "Reserved placeholder. Never available. Never call this.")
    putJsonObject("input_schema") {
        put("type", "object")
        putJsonObject("properties") {}
        putJsonArray("required") {}
    }
    put("defer_loading", true)
}
