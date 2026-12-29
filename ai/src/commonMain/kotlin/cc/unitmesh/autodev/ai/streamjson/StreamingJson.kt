package cc.unitmesh.autodev.ai.streamjson

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*

/** Object keys are string primitives and array indices are numeric primitives. */
typealias JsonPath = List<JsonPrimitive>

sealed interface JsonChange {
    val path: JsonPath

    data class Set(override val path: JsonPath, val value: JsonElement) : JsonChange
    data class Append(override val path: JsonPath, val text: String) : JsonChange
}

/**
 * One incremental JSON value. Changes describe committed scalars and visible string
 * fragments. A container at path length 32 is updated in full when it closes.
 */
class StreamingJsonParser {
    private val reader = JsonReader(Elements)

    fun append(text: String): List<JsonChange> = buildList {
        reader.read(text) { path, value, suffix ->
            add(if (value != null) JsonChange.Set(path, value) else JsonChange.Append(path, suffix!!))
        }
    }

    /**
     * Null means no value yet. JSON null is [JsonNull]. Snapshots share completed
     * subtrees and can lag on large open values to bound cumulative copying.
     */
    fun snapshot(): JsonElement? = reader.snapshot()
}

/** Best-effort one-shot preview of a possibly incomplete document. */
fun parseStreamingJson(partialJson: String?): JsonElement = preview(partialJson, Elements)

data class ToolCallArguments(val arguments: JsonObject, val argumentsError: String? = null)

data class ReplacedArguments(val delta: String?, val arguments: JsonObject)

/** Accept only a complete object, repairing string escapes and raw controls. */
fun parseToolCallArguments(json: String?): ToolCallArguments =
    readArguments(json, Elements) { value, error -> ToolCallArguments(value.jsonObject, error) }

/** Keep this state per tool call. Only [finish] validates the complete input. */
class ToolCallArgumentsStream {
    private val buffer = ArgumentBuffer(Elements)

    val text: String get() = buffer.text

    fun append(delta: String): JsonObject = buffer.append(delta).jsonObject

    /** A null delta means the provider replaced the prefix instead of extending it. */
    fun replace(text: String): ReplacedArguments {
        val delta = buffer.replace(text)
        return ReplacedArguments(delta, buffer.arguments.jsonObject)
    }

    fun finish(): ToolCallArguments = parseToolCallArguments(text)
}

// Project each completed container once. The JS bridge can build native values
// at the same boundary, without a recursive conversion or JSON round trip.
internal interface Values<V : Any> {
    val sharedStrings: Boolean
    fun string(text: String): V
    fun scalar(token: String): V
    fun isObject(value: V): Boolean
    fun array(items: List<V>, tail: V? = null): V
    fun obj(fields: Map<String, V> = emptyMap(), key: String? = null, tail: V? = null): V
}

private object Elements : Values<JsonElement> {
    override val sharedStrings = false
    override fun string(text: String) = JsonPrimitive(text)
    override fun isObject(value: JsonElement) = value is JsonObject

    @OptIn(ExperimentalSerializationApi::class)
    override fun scalar(token: String): JsonElement = when (token) {
        "true" -> JsonPrimitive(true)
        "false" -> JsonPrimitive(false)
        "null" -> JsonNull
        else -> JsonUnquotedLiteral(token) // Already validated as a JSON number.
    }

    override fun array(items: List<JsonElement>, tail: JsonElement?) =
        JsonArray(if (tail == null) items.toList() else items + tail)

    override fun obj(fields: Map<String, JsonElement>, key: String?, tail: JsonElement?) =
        JsonObject(if (key != null && tail != null) fields + (key to tail) else fields.toMap())
}

internal fun <V : Any> preview(input: String?, values: Values<V>): V {
    val text = input?.trim().orEmpty()
    // The one-shot API treats an incomplete root null as an absent value.
    if (text.isEmpty() || (text != "null" && "null".startsWith(text))) return values.obj()
    val reader = JsonReader(values)
    reader.read(text)
    return reader.snapshot(singlePass = true) ?: values.obj()
}

internal inline fun <V : Any, R> readArguments(
    input: String?,
    values: Values<V>,
    result: (V, String?) -> R,
): R {
    if (input.isNullOrBlank()) return result(values.obj(), null)
    val value = try {
        JsonReader(values, strict = true).document(input)
    } catch (e: IllegalArgumentException) {
        val message = e.message ?: "Invalid JSON"
        return result(values.obj(), "$message\n\nReceived arguments:\n$input")
    }
    if (values.isObject(value)) return result(value, null)
    return result(values.obj(), "Tool arguments must be a JSON object\n\nReceived arguments:\n$input")
}

internal class ArgumentBuffer<V : Any>(private val values: Values<V>) {
    private var raw = StringBuilder()
    private var reader = JsonReader(values)
    private val empty = values.obj()

    val text: String get() = raw.toString()
    val arguments: V get() = reader.snapshot()?.takeIf { values.isObject(it) } ?: empty

    fun append(delta: String): V {
        raw.append(delta)
        reader.read(delta)
        return arguments
    }

    fun replace(text: String): String? {
        if (text.startsWith(raw)) {
            val delta = text.substring(raw.length)
            if (delta.isNotEmpty()) append(delta)
            return delta
        }
        raw = StringBuilder()
        reader = JsonReader(values)
        append(text)
        return null
    }
}
