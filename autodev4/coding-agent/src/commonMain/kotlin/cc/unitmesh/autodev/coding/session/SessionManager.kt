package cc.unitmesh.autodev.coding.session

import kotlin.time.Instant
import kotlinx.serialization.json.*

class SessionTreeNode internal constructor(
    val entry: JsonObject,
    val label: String?,
    val labelTimestamp: String?,
) {
    internal val descendants = mutableListOf<SessionTreeNode>()
    val children: List<SessionTreeNode> get() = descendants
}

/** Single-owner session log. Only the active leaf changes when navigating the tree. */
class SessionManager private constructor(val cwd: String) {
    companion object {
        fun inMemory(
            cwd: String = ".",
            id: String? = null,
            entries: List<JsonObject> = emptyList(),
            parentSession: String? = null,
        ) = SessionManager(cwd).apply { loadEntries(entries, id, parentSession) }
    }

    private val log = mutableListOf<JsonObject>()
    private val index = mutableMapOf<String, JsonObject>()
    private val labels = linkedMapOf<String, JsonObject>()
    internal var beforeAppend: ((JsonObject) -> Unit)? = null
    private var beforeSelect: ((String?) -> Unit)? = null
    private var beforeCommit: ((List<JsonObject>, String?) -> Unit)? = null
    private var hydrator: (() -> Unit)? = null

    /** Reload journal rows that are outside the current working set before tree access. */
    fun attachHydrator(block: () -> Unit) {
        hydrator = block
    }

    private fun ensureHydrated() {
        hydrator?.invoke()
    }

    /** Load omitted journal rows without changing the selected leaf. */
    fun hydrate() {
        ensureHydrated()
    }

    /** A failed append must leave the entry invisible in both the tree and the active branch. */
    fun attachJournal(write: (JsonObject) -> Unit) = attachJournal(null, write)

    /** A host may persist an explicit leaf selection without appending a synthetic conversation entry. */
    fun attachJournal(select: ((String?) -> Unit)?, write: (JsonObject) -> Unit) =
        attachJournal(select, write, null)

    /**
     * [commit] persists a validated batch of entries and the resulting leaf in one host transaction.
     * Boundary drafts use this path so a mid-commit failure cannot leave a partial journal.
     */
    fun attachJournal(
        select: ((String?) -> Unit)?,
        write: (JsonObject) -> Unit,
        commit: ((entries: List<JsonObject>, leafId: String?) -> Unit)?,
    ) {
        check(beforeAppend == null) { "A journal is already attached" }
        beforeSelect = select
        beforeAppend = write
        beforeCommit = commit
    }

    internal val supportsBatchCommit: Boolean get() = beforeCommit != null

    /** Persist [entries] and [leafId] without publishing them to the in-memory tree. */
    internal fun commitJournal(entries: List<JsonObject>, leafId: String?) {
        checkNotNull(beforeCommit)(entries, leafId)
    }

    /** Publish entries that a successful [commitJournal] already wrote. */
    internal fun publishCommitted(entries: List<JsonObject>) {
        for (entry in entries) record(entry)
    }

    lateinit var header: JsonObject
        private set
    val sessionId: String get() = header.entryId
    var sessionName: String? = null
        private set
    var leafId: String? = null
        private set
    val leafEntry: JsonObject? get() = leafId?.let(index::get)
    val entryCount: Int get() = log.size

    fun newSession(id: String? = null, parentSession: String? = null) = loadEntries(emptyList(), id, parentSession)

    /** Headerless snapshots already use current entry IDs, including their branch links. */
    fun loadEntries(entries: List<JsonObject>, id: String? = null, parentSession: String? = null) {
        check(beforeAppend == null) { "Cannot replace a journaled session. Open a new session instead." }
        val stored = entries.any { it.type == "session" }
        val records = if (stored) migrateSessionEntries(entries) else entries
        val nextHeader = records.firstOrNull { it.type == "session" } ?: newHeader(cwd, id, parentSession)
        require(records.all { it.text("id") != null }) { "Missing session entry id" }
        header = nextHeader
        log.clear()
        index.clear()
        labels.clear()
        sessionName = null
        leafId = null
        for (entry in records) if (entry.type != "session") record(entry)
    }

    private fun record(entry: JsonObject) {
        log.add(entry)
        index[entry.entryId] = entry
        leafId = entry.entryId
        when (entry.type) {
            "session_info" -> sessionName = entry.text("name")?.trim()?.takeIf { it.isNotEmpty() }
            "label" -> entry.text("targetId")?.let { target ->
                if (entry.text("label").isNullOrEmpty()) labels.remove(target) else labels[target] = entry
            }
        }
    }

    private fun append(
        type: String,
        parent: String? = leafId,
        fields: JsonObjectBuilder.(id: String, time: String) -> Unit,
    ): JsonObject {
        val id = freshId(index.keys)
        val time = timestamp()
        val entry = buildJsonObject {
            put("type", type)
            put("id", id)
            put("parentId", JsonPrimitive(parent))
            put("timestamp", time)
            fields(id, time)
        }
        // Publish to the index only after a synchronous host write succeeds.
        beforeAppend?.invoke(entry)
        record(entry)
        return entry
    }

    fun appendMessage(message: JsonObject) = append("message") { _, _ -> put("message", message) }.entryId

    fun appendThinkingLevelChange(level: String) =
        append("thinking_level_change") { _, _ -> put("thinkingLevel", level) }.entryId

    fun appendModelChange(provider: String, modelId: String) = append("model_change") { _, _ ->
        put("provider", provider)
        put("modelId", modelId)
    }.entryId

    fun appendUsage(kind: String, provider: String, model: String, usage: JsonObject, note: String? = null) =
        append("usage") { _, _ ->
            put("kind", kind)
            put("provider", provider)
            put("model", model)
            put("usage", usage)
            if (!note.isNullOrEmpty()) put("note", note)
        }

    fun appendCustomEntry(customType: String, data: JsonElement? = null) = append("custom") { _, _ ->
        put("customType", customType)
        data?.let { put("data", it) }
    }.entryId

    fun appendCustomMessageEntry(
        customType: String, content: JsonElement, display: Boolean, details: JsonElement? = null,
    ) = append("custom_message") { _, _ ->
        put("customType", customType)
        put("content", content)
        put("display", display)
        details?.let { put("details", it) }
    }.entryId

    fun appendSessionInfo(name: String) = append("session_info") { _, _ ->
        put("name", name.replace(Regex("[\r\n]+"), " ").trim())
    }.entryId

    fun appendLabelChange(targetId: String, label: String?): String {
        requireEntry(targetId)
        return append("label") { _, _ ->
            put("targetId", targetId)
            label?.let { put("label", it) }
        }.entryId
    }

    fun appendContextEdit(targetId: String, replacement: JsonObject?): String {
        val content = replacement?.get("content")
        require(replacement == null || content is JsonArray || (content is JsonPrimitive && content.isString)) {
            "Context edit replacement must be null or contain string/array content"
        }
        val target = requireEntry(targetId)
        require(getBranch().any { it.entryId == targetId }) { "Entry $targetId is not on the active branch" }
        val role = target.message?.text("role")
        require(target.type == "custom_message" ||
            (target.type == "message" && role in listOf("user", "assistant", "toolResult"))) {
            "Entry $targetId does not contribute editable model content"
        }
        return append("context_edit") { _, _ ->
            put("targetId", targetId)
            put("replacement", if (replacement == null || content == null) JsonNull
                else JsonObject(replacement + ("content" to normalizedContent(role, content))))
        }.entryId
    }

    private fun JsonObjectBuilder.summaryFields(
        summary: String, details: JsonElement?, fromHook: Boolean?, usage: JsonObject?,
    ) {
        put("summary", summary)
        details?.let { put("details", it) }
        fromHook?.let { put("fromHook", it) }
        usage?.let { put("usage", it) }
    }

    fun appendCompaction(
        summary: String, firstKeptEntryId: String?, tokensBefore: Int,
        details: JsonElement? = null, fromHook: Boolean? = null, usage: JsonObject? = null,
    ) = append("compaction") { id, time ->
        summaryFields(summary, details, fromHook, usage)
        put("firstKeptEntryId", firstKeptEntryId ?: id)
        put("tokensBefore", tokensBefore)
        systemCheckpoint(buildSessionContext().messages, Instant.parse(time).toEpochMilliseconds())
            ?.let { put("systemMessage", it) }
    }.entryId

    fun branchWithSummary(
        branchFromId: String?, summary: String,
        details: JsonElement? = null, fromHook: Boolean? = null, usage: JsonObject? = null,
    ): String {
        if (branchFromId != null) requireEntry(branchFromId)
        return append("branch_summary", branchFromId) { _, _ ->
            summaryFields(summary, details, fromHook, usage)
            put("fromId", leafId ?: "root")
        }.entryId
    }

    private fun requireEntry(id: String) = requireNotNull(index[id]) { "Entry $id not found" }

    /** Load journal rows that are not yet in the working set, without moving the active leaf. */
    fun hydrate(entries: List<JsonObject>) {
        val leaf = leafId
        for (entry in entries) {
            if (entry.entryId in index) continue
            log.add(entry)
            index[entry.entryId] = entry
        }
        sessionName = null
        labels.clear()
        for (entry in log) {
            when (entry.type) {
                "session_info" -> sessionName = entry.text("name")?.trim()?.takeIf { it.isNotEmpty() }
                "label" -> entry.text("targetId")?.let { target ->
                    if (entry.text("label").isNullOrEmpty()) labels.remove(target) else labels[target] = entry
                }
            }
        }
        // A concurrent append may have selected a newer leaf while omitted rows were loading.
        if (leafId == leaf) leafId = leaf
    }

    fun getEntries(): List<JsonObject> = log.toList()
    fun getEntry(id: String): JsonObject? {
        ensureHydrated()
        return index[id]
    }
    fun getChildren(parentId: String?): List<JsonObject> = log.filter { it.text("parentId") == parentId }
    fun getLabel(id: String): String? = labels[id]?.text("label")
    fun getBranch(fromId: String? = null): List<JsonObject> = branchPath(index, fromId ?: leafId)
    fun buildContextEntries(): List<JsonObject> = compactPath(getBranch())
    fun buildSessionContext(): SessionContext = projectPath(getBranch())
    fun buildSessionProjection(): SessionProjection = projection(getBranch())

    fun getTree(): List<SessionTreeNode> {
        ensureHydrated()
        val nodes = index.mapValues { (id, entry) ->
            SessionTreeNode(entry, getLabel(id), labels[id]?.text("timestamp"))
        }
        val roots = mutableListOf<SessionTreeNode>()
        for (node in nodes.values) {
            val parent = node.entry.text("parentId")?.let(nodes::get)
            if (parent == null || parent === node) roots.add(node) else parent.descendants.add(node)
        }
        for (node in nodes.values) {
            if (node.children.size > 1) node.descendants.sortBy { it.entry.timeMillis() }
        }
        return roots
    }

    fun branch(branchFromId: String) {
        ensureHydrated()
        requireEntry(branchFromId)
        if (leafId != branchFromId) beforeSelect?.invoke(branchFromId)
        leafId = branchFromId
    }

    fun resetLeaf() {
        if (leafId != null) beforeSelect?.invoke(null)
        leafId = null
    }

    fun createBranchedSession(leafId: String) = loadEntries(branchedEntries(leafId, null))

    internal fun branchedEntries(leafId: String, parentSession: String?): List<JsonObject> {
        requireEntry(leafId)
        val path = getBranch(leafId)
        // A compaction can point at a label. Move that boundary to the next retained entry.
        val redirects = mutableMapOf<String, String>()
        var next: String? = null
        for (entry in path.asReversed()) {
            if (entry.type != "label") next = entry.entryId
            else if (next != null) redirects[entry.entryId] = next
        }

        val result = mutableListOf(newHeader(cwd, null, parentSession))
        val retained = mutableSetOf<String>()
        var parent: String? = null
        for (entry in path) {
            if (entry.type == "label") continue
            val fields = entry.toMutableMap()
            fields["parentId"] = JsonPrimitive(parent)
            if (entry.type == "compaction") {
                entry.text("firstKeptEntryId")?.let { redirects[it] }?.let { fields["firstKeptEntryId"] = JsonPrimitive(it) }
            }
            result.add(JsonObject(fields))
            retained.add(entry.entryId)
            parent = entry.entryId
        }
        for ((target, label) in labels) {
            if (target !in retained) continue
            val id = freshId(retained)
            result.add(JsonObject(label + mapOf("id" to JsonPrimitive(id), "parentId" to JsonPrimitive(parent))))
            retained.add(id)
            parent = id
        }
        return result
    }
}
