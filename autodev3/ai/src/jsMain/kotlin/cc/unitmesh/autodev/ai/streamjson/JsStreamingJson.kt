@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai.streamjson

import kotlin.js.json
import kotlinx.serialization.json.int

// Kotlin null means absent. Keep JSON null distinct until writing a JS value.
private object NullValue

private fun export(value: Any?): dynamic = when {
    value == null -> undefined
    value === NullValue -> null
    else -> value
}

private object JsValues : Values<Any> {
    // Kotlin/JS StringBuilder holds an immutable JS string.
    override val sharedStrings = true
    override fun string(text: String) = text

    override fun scalar(token: String): Any = when (token) {
        "true" -> true
        "false" -> false
        "null" -> NullValue
        else -> token.toDouble()
    }

    override fun isObject(value: Any): Boolean =
        value !== NullValue && jsTypeOf(value) == "object" && !js("Array").isArray(value)

    override fun array(items: List<Any>, tail: Any?): Any {
        val result = arrayOfNulls<Any>(items.size + if (tail == null) 0 else 1)
        for (i in items.indices) result[i] = export(items[i])
        if (tail != null) result[items.size] = export(tail)
        return result
    }

    override fun obj(fields: Map<String, Any>, key: String?, tail: Any?): Any {
        val result = json()
        for ((name, value) in fields) put(result, name, export(value))
        if (key != null && tail != null) put(result, key, export(tail))
        return result
    }

    private fun put(target: dynamic, key: String, value: dynamic) {
        if (key == "__proto__") {
            js("Object").defineProperty(target, key, json(
                "enumerable" to true, "configurable" to true, "writable" to true, "value" to value,
            ))
        } else target[key] = value
    }
}

@JsExport
fun jsParseStreamingJson(partialJson: String? = null): dynamic = export(preview(partialJson, JsValues))

@JsExport
fun jsParseToolCallArguments(jsonText: String? = null): dynamic =
    readArguments(jsonText, JsValues) { value, error ->
        val result = json("arguments" to value)
        if (error != null) result["argumentsError"] = error
        result
    }

@JsExport
class JsStreamingJsonParser {
    private val reader = JsonReader(JsValues)

    fun append(text: String): dynamic {
        val changes: dynamic = js("[]")
        reader.read(text) { path, value, suffix ->
            val keys = Array<Any>(path.size) { i ->
                val key = path[i]
                if (key.isString) key.content else key.int
            }
            changes.push(
                if (value != null) json("kind" to "set", "path" to keys, "value" to export(value))
                else json("kind" to "append", "path" to keys, "text" to suffix)
            )
        }
        return changes
    }

    fun snapshot(): dynamic = export(reader.snapshot())
}

@JsExport
class JsToolCallArgumentsStream {
    private val buffer = ArgumentBuffer(JsValues)

    val text: String get() = buffer.text

    fun append(delta: String): dynamic = buffer.append(delta)

    fun replace(text: String): dynamic {
        val delta = buffer.replace(text)
        return json("delta" to (delta ?: undefined), "arguments" to buffer.arguments)
    }

    fun finish(): dynamic = jsParseToolCallArguments(text)
}
