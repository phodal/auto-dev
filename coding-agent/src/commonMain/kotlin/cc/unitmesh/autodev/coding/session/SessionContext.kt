package cc.unitmesh.autodev.coding.session

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Transcript
import kotlinx.serialization.json.*

data class SessionContext(
    val messages: List<JsonObject>,
    val thinkingLevel: String,
    val model: JsonObject?,
)

data class ProjectedSessionEntry(val sourceEntry: JsonObject, val messages: List<JsonObject>)

data class SessionProjection(val entries: List<ProjectedSessionEntry>, val context: SessionContext)

internal fun branchPath(index: Map<String, JsonObject>, leafId: String?): List<JsonObject> {
    val path = mutableListOf<JsonObject>()
    val seen = mutableSetOf<String>()
    var id = leafId
    while (id != null && seen.add(id)) {
        val entry = index[id] ?: break
        path.add(entry)
        id = entry.text("parentId")
    }
    path.reverse()
    return path
}

private fun sessionPath(entries: List<JsonObject>, leafId: String?): List<JsonObject> {
    if (leafId == null) return emptyList()
    val index = entries.associateBy { it.entryId }
    return branchPath(index, if (leafId in index) leafId else entries.lastOrNull()?.entryId)
}

fun getLatestCompactionEntry(entries: List<JsonObject>) = entries.lastOrNull { it.type == "compaction" }

internal fun compactPath(path: List<JsonObject>): List<JsonObject> {
    val checkpoint = path.indexOfLast { it.type == "compaction" }
    if (checkpoint < 0) return path
    val keepId = path[checkpoint].text("firstKeptEntryId")
    return buildList {
        add(path[checkpoint])
        var keeping = false
        for (i in 0 until checkpoint) {
            val entry = path[i]
            if (entry.entryId == keepId) keeping = true
            if (keeping && !(entry.type == "message" && entry.message?.text("role") == "system")) add(entry)
        }
        for (i in checkpoint + 1 until path.size) add(path[i])
    }
}

/** The client transcript follows the selected branch and its edits, including turns before compaction. */
fun buildConversationMessages(entries: List<JsonObject>, leafId: String?): List<JsonObject> {
    if (leafId == null) return emptyList()
    val path = branchPath(entries.associateBy { it.entryId }, leafId)
    val edits = path.filter { it.type == "context_edit" }.associateBy { it.text("targetId") }
    return path.filter { it.isConversation }.flatMap { projectContextEntry(it, edits[it.entryId]) }
}

fun buildContextEntries(
    entries: List<JsonObject>,
    leafId: String? = entries.lastOrNull()?.entryId,
): List<JsonObject> = compactPath(sessionPath(entries, leafId))

private fun JsonObject.withDefaultContent(default: JsonElement): JsonObject =
    if ((get("content") ?: JsonNull) == JsonNull) JsonObject(this + ("content" to default)) else this

fun sessionEntryToContextMessages(entry: JsonObject): List<JsonObject> {
    fun synthetic(role: String, vararg keys: String) = buildJsonObject {
        put("role", role)
        put("timestamp", entry.timeMillis())
        for (key in keys) entry[key]?.let { put(key, it) }
    }
    return when (entry.type) {
        "message" -> {
            val message = entry.message ?: return emptyList()
            val normalized = when (message.text("role")) {
                "system" -> message.withDefaultContent(JsonPrimitive(""))
                "user", "assistant", "toolResult" -> message.withDefaultContent(JsonArray(emptyList()))
                else -> message
            }
            listOf(normalized)
        }
        "custom_message" -> listOf(
            synthetic("custom", "customType", "content", "display", "details").withDefaultContent(JsonArray(emptyList()))
        )
        "branch_summary" -> if (entry.text("summary").isNullOrEmpty()) emptyList()
            else listOf(synthetic("branchSummary", "summary", "fromId"))
        "compaction" -> listOfNotNull(
            entry["systemMessage"] as? JsonObject,
            synthetic("compactionSummary", "summary", "tokensBefore"),
        )
        else -> emptyList()
    }
}

internal fun normalizedContent(role: String?, content: JsonElement): JsonElement {
    if ((role == "assistant" || role == "toolResult") && content is JsonPrimitive && content.isString) {
        return buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", content) }) }
    }
    return content
}

fun projectContextEntry(entry: JsonObject, edit: JsonObject?): List<JsonObject> {
    if (edit == null) return sessionEntryToContextMessages(entry)
    if (edit["replacement"] == JsonNull) return emptyList()
    val content = (edit["replacement"] as? JsonObject)?.get("content") ?: return sessionEntryToContextMessages(entry)
    return sessionEntryToContextMessages(entry).map { message ->
        when (val role = message.text("role")) {
            "user", "assistant", "toolResult", "custom" ->
                JsonObject(message + ("content" to normalizedContent(role, content)))
            else -> message
        }
    }
}

// Settings survive compaction. Edits apply only within the retained part of this branch.
internal fun projectPath(path: List<JsonObject>, sources: MutableList<ProjectedSessionEntry>? = null): SessionContext {
    var level = "off"
    var model: JsonObject? = null
    fun selectModel(source: JsonObject, key: String) = buildJsonObject {
        source["provider"]?.let { put("provider", it) }
        source[key]?.let { put("modelId", it) }
    }
    for (entry in path) {
        when (entry.type) {
            "thinking_level_change" -> level = entry.text("thinkingLevel") ?: level
            "model_change" -> model = selectModel(entry, "modelId")
            "message" -> entry.message?.let { if (it.text("role") == "assistant") model = selectModel(it, "model") }
        }
    }
    val selected = compactPath(path)
    val edits = mutableMapOf<String, JsonObject>()
    for (entry in selected) {
        if (entry.type == "context_edit") entry.text("targetId")?.let { edits[it] = entry }
    }
    val messages = mutableListOf<JsonObject>()
    selected.forEachIndexed { index, entry ->
        val contribution = if (index > 0 && entry.type == "compaction") emptyList()
            else projectContextEntry(entry, edits[entry.entryId])
        sources?.add(ProjectedSessionEntry(entry, contribution))
        if (contribution.isNotEmpty()) messages.addAll(contribution)
    }
    return SessionContext(messages, level, model)
}

internal fun projection(path: List<JsonObject>): SessionProjection {
    val sources = mutableListOf<ProjectedSessionEntry>()
    return SessionProjection(sources, projectPath(path, sources))
}

fun buildSessionProjection(
    entries: List<JsonObject>,
    leafId: String? = entries.lastOrNull()?.entryId,
): SessionProjection = projection(sessionPath(entries, leafId))

fun buildSessionContext(
    entries: List<JsonObject>,
    leafId: String? = entries.lastOrNull()?.entryId,
): SessionContext = projectPath(sessionPath(entries, leafId))

internal fun systemCheckpoint(messages: List<JsonObject>, timestamp: Long): JsonObject? {
    val head = Transcript.currentSystem(messages.filter { it.text("role") == "system" }.map(::Message)) ?: return null
    return JsonObject(head.fields + ("timestamp" to JsonPrimitive(timestamp)))
}
