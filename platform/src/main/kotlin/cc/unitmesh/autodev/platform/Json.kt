package cc.unitmesh.autodev.platform

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.yaml.snakeyaml.Yaml

val platformJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }

fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
fun JsonObject.arr(key: String): JsonArray = this[key] as? JsonArray ?: JsonArray(emptyList())
fun JsonObject.int(key: String): Int? = str(key)?.toIntOrNull()
fun JsonObject.long(key: String): Long? = str(key)?.toLongOrNull()

fun jsonOf(vararg pairs: Pair<String, Any?>): JsonObject = buildJsonObject {
    for ((key, value) in pairs) put(key, toJson(value))
}

fun toJson(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Map<*, *> -> JsonObject(value.entries.associate { it.key.toString() to toJson(it.value) })
    is Iterable<*> -> JsonArray(value.map(::toJson))
    else -> JsonPrimitive(value.toString())
}

fun parseConfigSource(source: String, format: String): JsonObject {
    val trimmed = source.trim()
    if (format.equals("json", true) || trimmed.startsWith("{")) {
        return platformJson.parseToJsonElement(trimmed).jsonObject
    }
    val loaded = Yaml().load<Any?>(source) ?: emptyMap<String, Any?>()
    return toJson(loaded).jsonObject
}

fun JsonElement.asObject(): JsonObject = jsonObject
fun JsonElement.asArray(): JsonArray = jsonArray
fun JsonElement.asString(): String = jsonPrimitive.content
