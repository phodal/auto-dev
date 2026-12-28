package cc.unitmesh.autodev.durable

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

fun JsonObject.requiredText(key: String): String =
    requireNotNull((get(key) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content) {
        "Missing or invalid $key"
    }

fun JsonObject.optionalParentId(): String? {
    require("parentId" in this) { "Missing parentId" }
    return when (val parent = this["parentId"]) {
        JsonNull -> null
        is JsonPrimitive -> parent.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Invalid session parent")
        else -> throw IllegalArgumentException("Invalid session parent")
    }
}

/** Validate one append-only journal entry against the IDs already stored for this session. */
fun validateJournalEntry(sessionId: String, entry: JsonObject, known: (String) -> Boolean): String {
    val id = entry.requiredText("id")
    require(id != sessionId && !known(id)) { "Duplicate session entry id" }
    val parent = entry.optionalParentId()
    require(parent == null || known(parent)) { "Invalid session parent" }
    require(entry.requiredText("type") != "session") { "Unexpected session header" }
    return id
}

fun validateJournal(sessionId: String, header: JsonObject, entries: List<JsonObject>) {
    require(header.requiredText("type") == "session" && header.requiredText("id") == sessionId) {
        "Invalid or incompatible session header"
    }
    val ids = mutableSetOf<String>()
    for (entry in entries) ids.add(validateJournalEntry(sessionId, entry, ids::contains))
}
