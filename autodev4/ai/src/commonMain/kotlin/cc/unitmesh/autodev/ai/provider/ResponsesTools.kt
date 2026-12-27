package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.string
import kotlinx.serialization.json.*

internal class ResponsesGrammar(val syntax: String, val definition: String, val property: String)

internal fun responsesGrammarInput(name: String, arguments: JsonObject, property: String): String {
    val value = arguments[property] as? JsonPrimitive
    require(value != null && value.isString) {
        "Grammar tool call \"$name\" requires argument \"$property\" to be a string."
    }
    return value.content
}

internal fun JsonObject.responsesStrict(
    supported: Boolean, reject: ((String, JsonElement) -> Boolean)? = null,
): JsonObject? {
    val config = this["constrainedSampling"] as? JsonObject ?: return null
    if (config.string("type") != "json_schema") return null
    return try {
        if (reject == null || !supported) strictParameters(supported)
        else makeStrictJsonSchema(getValue("parameters").jsonObject, reject)
    } catch (failure: IllegalArgumentException) {
        if (config.string("strict") != "require") return null
        throw IllegalArgumentException(
            "Tool \"${string("name")}\" requires JSON-schema constrained sampling, but ${failure.message}."
        )
    }
}

internal fun JsonObject.responsesGrammar(): ResponsesGrammar? {
    val config = this["constrainedSampling"] as? JsonObject ?: return null
    if (config.string("type") != "grammar") return null
    val variants = config["variants"] as? JsonObject
    val lark = variants?.string("openai_lark")?.takeUnless { it.isBlank() }
    val regex = variants?.string("openai_regex")?.takeUnless { it.isBlank() }
    val error = "Tool \"${string("name")}\" cannot use grammar constrained sampling: "
    val definition = requireNotNull(lark ?: regex) { error + "no supported grammar variant was provided." }
    val schema = getValue("parameters").jsonObject
    require(schema.string("type") == "object") { error + "grammar constrained sampling requires an object parameter schema." }
    val key = (schema["required"] as? JsonArray)?.singleOrNull() as? JsonPrimitive
    require(key != null && key.isString) {
        error + "grammar constrained sampling requires exactly one required string property."
    }
    val property = (schema["properties"] as? JsonObject)?.get(key.content) as? JsonObject
    require(property != null) { error + "grammar constrained sampling requires a properties entry for ${key.content}." }
    require(property.string("type") == "string") {
        error + "grammar constrained sampling property ${key.content} must have type string."
    }
    return ResponsesGrammar(if (lark != null) "lark" else "regex", definition, key.content)
}

internal fun responsesTools(
    tools: List<JsonObject>, options: JsonObject, deferred: Boolean = options.enabled("toolSearchResult"),
) = buildJsonArray {
    val strictSupported = options.enabled("supportsStrictMode", true)
    for (tool in tools) addJsonObject {
        val grammar = if (options.enabled("supportsOpenAIGrammarTools")) tool.responsesGrammar() else null
        put("name", tool.getValue("name"))
        put("description", tool.getValue("description"))
        if (deferred) put("defer_loading", true)
        if (grammar != null) {
            put("type", "custom")
            putJsonObject("format") {
                put("type", "grammar")
                put("syntax", grammar.syntax)
                put("definition", grammar.definition)
            }
        } else {
            put("type", "function")
            val preferred = tool.responsesStrict(strictSupported)
            val strict = if (preferred != null) JsonPrimitive(true) else options["strict"] ?: JsonPrimitive(false)
            val schema = tool.getValue("parameters").jsonObject
            put("parameters", preferred ?: if (strict == JsonPrimitive(true)) makeStrictJsonSchema(schema) else schema)
            if (strictSupported) put("strict", strict)
        }
    }
}
