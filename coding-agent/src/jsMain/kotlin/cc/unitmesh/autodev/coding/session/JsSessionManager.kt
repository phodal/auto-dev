@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.session

import cc.unitmesh.autodev.agent.asJs
import cc.unitmesh.autodev.agent.asJson
import kotlin.js.json
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

private fun decode(value: dynamic) = asJson(value)
private fun optional(value: dynamic) = if (value === undefined) null else decode(value)
private fun obj(value: dynamic): JsonObject? = if (value == null) null else decode(value).jsonObject
private fun records(value: dynamic): List<JsonObject> =
    if (value == null) emptyList() else List(value.length as Int) { decode(value[it]).jsonObject }

private fun JsonElement.jsValue(): dynamic = asJs(this)
internal fun List<JsonObject>.jsArray(): dynamic {
    val result = js("[]")
    for (entry in this) result.push(entry.jsValue())
    return result
}
private fun SessionContext.jsContext(): dynamic = json(
    "messages" to messages.jsArray(), "thinkingLevel" to thinkingLevel, "model" to model?.jsValue(),
)

internal fun SessionProjection.jsProjection(): dynamic {
    val result = context.jsContext()
    val projected = js("[]")
    for (item in entries) {
        projected.push(json("sourceEntry" to item.sourceEntry.jsValue(), "messages" to item.messages.jsArray()))
    }
    result.entries = projected
    return result
}

private fun selectedLeaf(entries: List<JsonObject>, leafId: dynamic): String? =
    if (leafId === undefined) entries.lastOrNull()?.entryId else leafId as? String

@JsExport
fun jsBuildSessionContext(entries: dynamic, leafId: dynamic = undefined): dynamic {
    val items = records(entries)
    return buildSessionContext(items, selectedLeaf(items, leafId)).jsContext()
}

@JsExport
fun jsBuildContextEntries(entries: dynamic, leafId: dynamic = undefined): dynamic {
    val items = records(entries)
    val selected = buildContextEntries(items, selectedLeaf(items, leafId))
    // Return the original objects without encoding large retained histories a second time.
    val originals = js("new WeakMap()")
    for (i in items.indices) originals.set(items[i], entries[i])
    val result = js("[]")
    for (entry in selected) result.push(originals.get(entry))
    return result
}

@JsExport
fun jsBuildSessionProjection(entries: dynamic, leafId: dynamic = undefined): dynamic {
    val items = records(entries)
    return buildSessionProjection(items, selectedLeaf(items, leafId)).jsProjection()
}

@JsExport
fun jsMigrateSessionEntries(entries: dynamic) {
    val original = records(entries)
    val migrated = migrateSessionEntries(original)
    if (migrated === original) return
    // Pi callers retain references to the input array and its entry objects.
    migrated.forEachIndexed { i, entry ->
        val target = entries[i]
        val old = original[i]
        for (key in old.keys) if (key !in entry) js("Reflect").deleteProperty(target, key)
        for ((key, value) in entry) {
            if (old[key] == value) continue
            if (key == "message") target.message.role = entry.message?.text("role")
            else target[key] = value.jsValue()
        }
    }
}

@JsExport
fun jsParseSessionEntries(content: String): dynamic = parseSessionEntries(content).jsArray()

@JsExport
fun jsCurrentSessionVersion() = CURRENT_SESSION_VERSION

@JsExport
fun jsGetLatestCompactionEntry(entries: dynamic): dynamic = getLatestCompactionEntry(records(entries))?.jsValue()

@JsExport
fun jsSessionEntryToContextMessages(entry: dynamic): dynamic =
    sessionEntryToContextMessages(decode(entry).jsonObject).jsArray()

@JsExport
fun jsProjectContextEntry(entry: dynamic, edit: dynamic = undefined): dynamic =
    projectContextEntry(decode(entry).jsonObject, obj(edit)).jsArray()

@JsExport
fun jsAssertValidSessionId(id: dynamic) = assertValidSessionId(id as? String ?: "")

private fun sessionId(options: dynamic): String? {
    if (options is String) return options
    val id = options?.id
    if (id === undefined || options == null) return null
    require(id is String) { "Session id must be a string" }
    return id
}

private fun memory(cwd: dynamic, options: dynamic, entries: dynamic) = SessionManager.inMemory(
    resolvePath(cwd as? String ?: "."), sessionId(options), records(entries), options?.parentSession as? String,
)

@JsExport
fun jsSessionInMemory(cwd: dynamic = undefined, id: dynamic = undefined, entries: dynamic = undefined) =
    JsSessionManager(memory(cwd, id, entries))

@JsExport
fun jsSessionCreate(cwd: dynamic, sessionDir: dynamic = undefined, id: dynamic = undefined): JsSessionManager {
    val session = memory(cwd, id, undefined)
    return JsSessionManager(session, sessionStorage(session.cwd, sessionDir as? String))
}

@JsExport
fun jsSessionOpen(path: String, sessionDir: dynamic = undefined, cwdOverride: dynamic = undefined): JsSessionManager {
    val source = resolvePath(path)
    val session = openSession(source, cwdOverride as? String)
    val file = sessionStorage(session.cwd, sessionDir as? String, parentDirectory(source))
    return JsSessionManager(session, file, source)
}

@JsExport
fun jsSessionForkFrom(
    sourcePath: String, targetCwd: String, sessionDir: dynamic = undefined, options: dynamic = undefined,
): JsSessionManager {
    val source = resolvePath(sourcePath)
    val entries = readSession(source)
    require(entries.isNotEmpty()) { "Cannot fork: source session file is empty or invalid: $source" }
    val history = migrateSessionEntries(entries).filterNot { it.type == "session" }
    val session = SessionManager.inMemory(resolvePath(targetCwd), sessionId(options), history, source)
    return JsSessionManager(session, sessionStorage(session.cwd, sessionDir as? String), forceCreate = true)
}

@JsExport
class JsSessionManager internal constructor(
    private var session: SessionManager,
    private val file: SessionFile = SessionFile(null),
    path: String? = null,
    forceCreate: Boolean = false,
) {
    init {
        file.attach(session, path, forceCreate)
    }

    internal fun current() = session

    // JavaScript clients hold live entry references. Only materialize entries exposed to them.
    private val views = js("new WeakMap()")
    private fun view(entry: JsonObject): dynamic {
        if (views.has(entry) != true) views.set(entry, entry.jsValue())
        return views.get(entry)
    }
    private fun views(entries: List<JsonObject>) = entries.map { view(it) }.toTypedArray()
    private fun projection(): SessionProjection {
        val entries = session.getBranch().map { entry ->
            val exposed = views.get(entry)
            if (exposed == null) entry else decode(exposed).jsonObject
        }
        return buildSessionProjection(entries, session.leafId)
    }

    fun getSessionId() = session.sessionId
    fun getSessionName(): dynamic = session.sessionName ?: undefined
    fun getCwd() = session.cwd
    fun getSessionDir() = file.directory.orEmpty()
    fun getCustomSessionDir(): dynamic = file.customDirectory ?: undefined
    fun usesDefaultSessionDir() = file.customDirectory == null
    fun getSessionFile(): dynamic = file.path ?: undefined
    fun isPersisted() = file.directory != null
    fun getHeader(): dynamic = session.header.jsValue()
    fun getLeafId() = session.leafId
    fun getLeafEntry(): dynamic = session.leafEntry?.let(::view) ?: undefined
    fun getEntryCount() = session.entryCount
    fun getEntries(): dynamic = views(session.getEntries())
    fun getEntry(id: String): dynamic = session.getEntry(id)?.let(::view) ?: undefined
    fun getChildren(parentId: String?): dynamic = views(session.getChildren(parentId))
    fun getLabel(id: String): dynamic = session.getLabel(id) ?: undefined
    fun getBranch(fromId: dynamic = undefined): dynamic = views(session.getBranch(fromId as? String))
    fun buildContextEntries(): dynamic = views(session.buildContextEntries())
    fun buildSessionContext(): dynamic = projection().context.jsContext()
    fun buildSessionProjection(): dynamic = projection().jsProjection()

    fun getTree(): dynamic {
        val roots = js("[]")
        val pending = ArrayDeque<Pair<SessionTreeNode, dynamic>>()
        for (root in session.getTree()) pending.addLast(Pair(root, roots))
        while (pending.isNotEmpty()) {
            val (node, output) = pending.removeFirst()
            val children = js("[]")
            val item = json("entry" to view(node.entry), "children" to children)
            node.label?.let { item["label"] = it }
            node.labelTimestamp?.let { item["labelTimestamp"] = it }
            output.push(item)
            for (child in node.children) pending.addLast(Pair(child, children))
        }
        return roots
    }

    fun appendMessage(message: dynamic): String {
        val id = session.appendMessage(decode(message).jsonObject)
        view(requireNotNull(session.getEntry(id))).message = message
        return id
    }
    fun appendThinkingLevelChange(level: String) = session.appendThinkingLevelChange(level)
    fun appendModelChange(provider: String, modelId: String) = session.appendModelChange(provider, modelId)
    fun appendSessionInfo(name: String) = session.appendSessionInfo(name)
    fun appendLabelChange(targetId: String, label: dynamic = undefined) =
        session.appendLabelChange(targetId, label as? String)
    fun appendUsage(kind: String, provider: String, model: String, usage: dynamic, note: dynamic = undefined): dynamic =
        session.appendUsage(kind, provider, model, decode(usage).jsonObject, note as? String).jsValue()
    fun appendCustomEntry(customType: String, data: dynamic = undefined) =
        session.appendCustomEntry(customType, optional(data))
    fun appendCustomMessageEntry(customType: String, content: dynamic, display: Boolean, details: dynamic = undefined) =
        session.appendCustomMessageEntry(customType, decode(content), display, optional(details))
    fun appendContextEdit(targetId: String, replacement: dynamic) = session.appendContextEdit(targetId, obj(replacement))

    fun appendCompaction(
        summary: String, firstKeptEntryId: dynamic, tokensBefore: Int,
        details: dynamic = undefined, fromHook: dynamic = undefined, usage: dynamic = undefined,
    ) = session.appendCompaction(
        summary, firstKeptEntryId as? String, tokensBefore, optional(details), fromHook as? Boolean, obj(usage),
    )

    fun branch(branchFromId: String) = session.branch(branchFromId)
    fun resetLeaf() = session.resetLeaf()
    fun branchWithSummary(
        branchFromId: dynamic, summary: String,
        details: dynamic = undefined, fromHook: dynamic = undefined, usage: dynamic = undefined,
    ) = session.branchWithSummary(branchFromId as? String, summary, optional(details), fromHook as? Boolean, obj(usage))

    private fun replace(next: SessionManager, path: String? = null): dynamic {
        file.attach(next, path)
        session = next
        return getSessionFile()
    }

    fun createBranchedSession(leafId: String): dynamic {
        val entries = session.branchedEntries(leafId, file.path.takeIf { isPersisted() })
        return replace(SessionManager.inMemory(session.cwd, entries = entries))
    }

    fun newSession(options: dynamic = undefined): dynamic = replace(memory(session.cwd, options, undefined))

    fun loadEntries(entries: dynamic, options: dynamic = undefined) {
        replace(memory(session.cwd, options, entries))
    }

    fun setSessionFile(path: String) {
        val source = resolvePath(path)
        replace(openSession(source, session.cwd, isPersisted()), source)
    }
}
