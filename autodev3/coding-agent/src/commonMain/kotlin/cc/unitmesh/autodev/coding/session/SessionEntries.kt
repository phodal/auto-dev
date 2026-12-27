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

fun assertValidSessionId(id: String) {
    require(sessionIdPattern.matches(id)) {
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

internal fun parseSessionLine(line: String): JsonObject? = try {
    if (line.isBlank()) null else Json.parseToJsonElement(line) as? JsonObject
} catch (_: IllegalArgumentException) {
    null
}

fun parseSessionEntries(content: String): List<JsonObject> =
    content.lineSequence().mapNotNull(::parseSessionLine).toList()

/** Upgrade a file snapshot, leaving the caller's JSON objects intact. */
fun migrateSessionEntries(entries: List<JsonObject>): List<JsonObject> {
    val version = entries.firstOrNull { it.type == "session" }?.text("version")?.toIntOrNull() ?: 1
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
                val keep = entry.text("firstKeptEntryIndex")?.toIntOrNull()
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
