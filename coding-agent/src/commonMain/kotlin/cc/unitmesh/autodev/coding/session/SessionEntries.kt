@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package cc.unitmesh.autodev.coding.session

import cc.unitmesh.autodev.ai.uuidv7
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.serialization.json.*

const val CURRENT_SESSION_VERSION = 3

internal fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
internal val JsonObject.type get() = text("type")
internal val JsonObject.entryId get() = requireNotNull(text("id")) { "Missing session entry id" }
internal val JsonObject.message get() = get("message") as? JsonObject
internal val JsonObject.isConversation get() =
    type == "message" && (message?.text("role") == "user" || message?.text("role") == "assistant")

internal fun JsonObject.timeMillis(): Long =
    text("timestamp")?.let { Instant.parseOrNull(it)?.toEpochMilliseconds() } ?: 0L

internal fun timestamp(): String {
    val now = Instant.fromEpochMilliseconds(Clock.System.now().toEpochMilliseconds()).toString()
    return if ('.' in now) now else now.removeSuffix("Z") + ".000Z"
}

internal fun freshId(existing: Set<String>): String {
    while (true) {
        val id = Uuid.random().toString().take(8)
        if (id !in existing) return id
    }
}

private val sessionIdPattern = Regex("[A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?")

fun isValidSessionId(id: String): Boolean = sessionIdPattern.matches(id)

fun assertValidSessionId(id: String) {
    require(isValidSessionId(id)) {
        "Session id must be non-empty, contain only alphanumeric characters, '-', '_', and '.', " +
            "and start and end with an alphanumeric character"
    }
}

internal fun newHeader(cwd: String, id: String?, parentSession: String?) = buildJsonObject {
    if (id != null) assertValidSessionId(id)
    put("type", "session")
    put("version", CURRENT_SESSION_VERSION)
    put("id", id ?: uuidv7())
    put("timestamp", timestamp())
    put("cwd", cwd)
    parentSession?.let { put("parentSession", it) }
}

// A bare CR is not a JSONL record boundary. Match the streaming file reader.
fun parseSessionEntries(content: String): List<JsonObject> =
    content.splitToSequence('\n').mapNotNull(::parseSessionLine).toList()

private fun JsonObject.requiredString(key: String): String =
    requireNotNull((get(key) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content) {
        "Missing or invalid session $key"
    }

private fun JsonElement.integerValue(): Int? {
    if (this !is JsonPrimitive) return null
    if (isString) return content.toIntOrNull()
    val number = doubleOrNull ?: return null
    return number.toInt().takeIf { it.toDouble() == number }
}

// Syntax errors are skipped per line. A parsed record with ambiguous identity
// must not become a leaf or cause a migration to rewrite a disconnected tree.
private fun validateStoredEntries(entries: List<JsonObject>): Int {
    val headerIndex = entries.indexOfFirst { it.type == "session" }
    if (headerIndex < 0) return 1
    val header = entries[headerIndex]
    header.requiredString("id")
    val version = header["version"]?.let {
        requireNotNull(it.integerValue()?.takeIf { n -> n >= 1 }) { "Invalid session version" }
    } ?: 1
    val seen = mutableSetOf<String>()
    for ((index, entry) in entries.withIndex()) {
        if (entry.requiredString("type") == "session") {
            require(index == headerIndex) { "Duplicate session header" }
        } else if (version >= 2) {
            val id = entry.requiredString("id")
            require(entry["parentId"] == JsonNull || entry.requiredString("parentId") in seen) {
                "Unknown session parent"
            }
            require(seen.add(id)) { "Duplicate session entry id" }
        }
    }
    return version
}

/** Upgrade a file snapshot, leaving the caller's JSON objects intact. */
fun migrateSessionEntries(entries: List<JsonObject>): List<JsonObject> {
    val version = validateStoredEntries(entries)
    if (version >= CURRENT_SESSION_VERSION) return entries

    val used = mutableSetOf<String>()
    val ids = if (version < 2) entries.map {
        if (it.type == "session") null else freshId(used).also { id -> used.add(id) }
    } else emptyList()
    var previous: String? = null
    return entries.mapIndexed { index, entry ->
        val fields = entry.toMutableMap()
        if (entry.type == "session") {
            fields["version"] = JsonPrimitive(CURRENT_SESSION_VERSION)
        } else if (version < 2) {
            fields["id"] = JsonPrimitive(ids[index])
            fields["parentId"] = JsonPrimitive(previous)
            previous = ids[index]
            if (entry.type == "compaction") {
                val keep = entry["firstKeptEntryIndex"]?.integerValue()
                if (keep != null) {
                    fields.remove("firstKeptEntryIndex")
                    ids.getOrNull(keep)?.let { fields["firstKeptEntryId"] = JsonPrimitive(it) }
                }
            }
        }
        val message = entry.message
        if (entry.type == "message" && message?.text("role") == "hookMessage") {
            fields["message"] = JsonObject(message + ("role" to JsonPrimitive("custom")))
        }
        JsonObject(fields)
    }
}
