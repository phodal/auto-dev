@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.schema

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Weak module cache: a compiled RegExp stays only while some instance still holds it.
private val regexCache: dynamic = js("new Map()")

private fun regexAlive(slot: dynamic): Boolean {
    if (slot == null || slot === undefined) return false
    val value = slot.deref()
    return value != null && value !== undefined
}

private fun dropDeadRegex(source: String) {
    if (!regexAlive(regexCache.get(source))) regexCache.delete(source)
}

private val regexCleanup: dynamic = run {
    val callback = { source: String -> dropDeadRegex(source) }
    js("new FinalizationRegistry(callback)")
}

internal fun sharedJsRegex(source: String): dynamic {
    val slot = regexCache.get(source)
    if (regexAlive(slot)) return slot.deref()
    val compiled = try {
        js("RegExp")(source, "u")
    } catch (_: dynamic) {
        js("RegExp")(source)
    }
    regexCache.set(source, js("new WeakRef(compiled)"))
    regexCleanup.register(compiled, source)
    return compiled
}

@JsExport
fun jsSharedRegexCount(): Int = regexCache.size as Int

/** Strong refs for patterns this compiled schema actually uses. */
internal class JsHeldPatterns {
    private val held: dynamic = js("new Map()")

    fun hold(source: String): dynamic {
        val existing = held.get(source)
        if (existing != null && existing !== undefined) return existing
        val regex = sharedJsRegex(source)
        held.set(source, regex)
        return regex
    }

    fun matches(source: String, input: String): Boolean = hold(source).test(input) as Boolean

    fun bind(schema: JsonElement, draft7: Boolean) {
        bindNode(schema, draft7)
    }

    private fun bindNode(node: JsonElement, draft7: Boolean) {
        when (node) {
            is JsonArray -> for (item in node) bindNode(item, draft7)
            is JsonObject -> bindObject(node, draft7)
            else -> {}
        }
    }

    private fun bindObject(node: JsonObject, draft7: Boolean) {
        val ref = node["\$ref"]
        if (draft7 && ref is JsonPrimitive && ref.isString) return
        val pattern = node["pattern"]
        if (pattern is JsonPrimitive && pattern.isString) hold(pattern.content)
        val patternProperties = node["patternProperties"]
        if (patternProperties is JsonObject) {
            for (key in patternProperties.keys) hold(key)
        }
        for (keyword in SCHEMA_NODES) node[keyword]?.let { bindNode(it, draft7) }
        for (keyword in SCHEMA_LISTS) node[keyword]?.let { bindNode(it, draft7) }
        when (val items = node["items"]) {
            is JsonArray -> for (item in items) bindNode(item, draft7)
            null -> {}
            else -> bindNode(items, draft7)
        }
        for (keyword in SCHEMA_MAPS) {
            val map = node[keyword] as? JsonObject ?: continue
            for (child in map.values) bindNode(child, draft7)
        }
        val dependencies = node["dependencies"] as? JsonObject ?: return
        for (child in dependencies.values) {
            if (child !is JsonArray) bindNode(child, draft7)
        }
    }
}

private val SCHEMA_NODES = listOf(
    "additionalItems", "additionalProperties", "contains", "not", "if", "then", "else",
    "unevaluatedProperties", "unevaluatedItems", "propertyNames",
)

private val SCHEMA_LISTS = listOf("allOf", "anyOf", "oneOf", "prefixItems")

private val SCHEMA_MAPS = listOf(
    "properties", "patternProperties", "\$defs", "definitions", "dependentSchemas",
)
