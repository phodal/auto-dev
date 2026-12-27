@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.session

import kotlin.js.json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private var fileHost: dynamic = null
private var defaultAgentDir: dynamic = null

/** The host can supply a path or a getter so changes to its environment are visible. */
@JsExport
fun jsSetSessionFileHost(host: dynamic, agentDir: dynamic = undefined) {
    fileHost = host
    defaultAgentDir = agentDir
}

internal fun host(): dynamic {
    check(fileHost != null) { "Session file access requires jsSetSessionFileHost(fs)" }
    return fileHost
}

private fun agentDirectory(): String? =
    (if (jsTypeOf(defaultAgentDir) == "function") defaultAgentDir() else defaultAgentDir) as? String

private val windows = js("typeof process !== 'undefined' && process.platform === 'win32'") as Boolean
private val separator = if (windows) "\\" else "/"

internal fun joined(dir: String, name: String) = dir.removeSuffix(separator) + separator + name

// Resolve lexically. A session may refer to a cwd which no longer exists.
internal fun resolvePath(input: String): String {
    val cwd = js("typeof process !== 'undefined' && typeof process.cwd === 'function' ? process.cwd() : '.'") as String
    var path = input
    if (path == "~" || path.startsWith("~/") || (windows && path.startsWith("~\\"))) {
        val home = js("typeof process !== 'undefined' && (process.env.USERPROFILE || process.env.HOME)") as? String
        if (home != null) path = home + path.drop(1)
    }
    if (windows) path = path.replace('/', '\\')
    if (!path.startsWith(separator) && !(windows && path.getOrNull(1) == ':')) path = joined(cwd, path)
    val root = when {
        windows && path.startsWith("\\\\") -> "\\\\"
        windows && path.getOrNull(1) == ':' -> path.take(2) + separator
        windows -> cwd.take(2) + separator
        path.startsWith('/') -> "/"
        else -> ""
    }
    val parts = mutableListOf<String>()
    for (part in path.removePrefix(root).split(separator)) when (part) {
        "", "." -> Unit
        ".." -> parts.removeLastOrNull()
        else -> parts.add(part)
    }
    return (root + parts.joinToString(separator)).ifEmpty { "." }
}

internal fun matchesCwd(stored: String?, cwd: String?): Boolean =
    cwd == null || (!stored.isNullOrEmpty() && resolvePath(stored).equals(cwd, ignoreCase = windows))

internal fun JsonObject.storedCwd() = (get("cwd") as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun sessionsRoot(agentDir: String? = agentDirectory()): String =
    joined(resolvePath(requireNotNull(agentDir) { "Supply sessionDir or configure the host agentDir" }), "sessions")

internal fun defaultDirectory(cwd: String, agentDir: String? = agentDirectory()): String {
    val encoded = resolvePath(cwd).replace('\\', '/').removePrefix("/").replace('/', '-').replace(':', '-')
    return joined(sessionsRoot(agentDir), "--$encoded--")
}

@JsExport
fun jsGetDefaultSessionDir(cwd: String, agentDir: dynamic = undefined): String {
    val directory = defaultDirectory(cwd, agentDir as? String ?: agentDirectory())
    host().mkdirSync(directory, json("recursive" to true))
    return directory
}

internal fun parentDirectory(path: String): String = path.substringBeforeLast(separator, ".").ifEmpty { separator }

internal fun sessionStorage(cwd: String, directory: String?, fallback: String? = null): SessionFile {
    val default = agentDirectory()?.let { defaultDirectory(cwd, it) }
    val custom = directory?.takeIf { it.isNotEmpty() }?.let(::resolvePath)
        ?.takeUnless { it.equals(default, ignoreCase = windows) }
    val target = requireNotNull(custom ?: default ?: fallback) { "Supply sessionDir or configure the host agentDir" }
    return SessionFile(target, custom)
}

private fun writeNew(path: String, session: SessionManager, extra: JsonObject? = null) {
    val fs = host()
    fs.mkdirSync(parentDirectory(path), json("recursive" to true))
    val fd = fs.openSync(path, "wx")
    try {
        try {
            fs.writeFileSync(fd, "${session.header}\n")
            for (entry in session.getEntries()) fs.writeFileSync(fd, "$entry\n")
            if (extra != null) fs.writeFileSync(fd, "$extra\n")
        } finally {
            fs.closeSync(fd)
        }
    } catch (failure: dynamic) {
        fs.unlinkSync(path)
        throw failure
    }
}

internal fun openSession(path: String, cwd: String?, persist: Boolean = true): SessionManager {
    val fs = host()
    val entries = readSession(path, repair = persist)
    if (entries.isEmpty() && fs.existsSync(path) == true) {
        require(fs.statSync(path).size == 0) { "Session file is not a valid pi session: $path" }
    }
    val migrated = if (entries.isEmpty()) entries else migrateSessionEntries(entries)
    val session = SessionManager.inMemory(resolvePath(cwd ?: entries.firstOrNull()?.storedCwd() ?: "."), entries = migrated)
    if (persist && migrated !== entries) {
        // Never truncate the original while writing a migration.
        val temporary = joined(parentDirectory(path), ".session-${freshId(emptySet())}.tmp")
        writeNew(temporary, session)
        try {
            fs.renameSync(temporary, path)
        } catch (failure: dynamic) {
            fs.unlinkSync(temporary)
            throw failure
        }
    }
    return session
}

private val fileTime = Regex("""\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z""")

internal class SessionFile(val directory: String?, val customDirectory: String? = directory) {
    var path: String? = null
        private set

    fun attach(session: SessionManager, existingPath: String?, forceCreate: Boolean = false) {
        if (directory == null) {
            path = existingPath
            return
        }
        val fs = host()
        val target = existingPath ?: run {
            assertValidSessionId(session.sessionId)
            val time = session.header.text("timestamp")?.takeIf(fileTime::matches) ?: timestamp()
            joined(requireNotNull(directory), "${time.replace(':', '-').replace('.', '-')}_${session.sessionId}.jsonl")
        }
        var flushed = existingPath != null && fs.existsSync(target) == true
        if (flushed && fs.statSync(target).size == 0) {
            fs.appendFileSync(target, "${session.header}\n")
        } else if (!flushed && (forceCreate || session.getEntries().any { it.isConversation })) {
            writeNew(target, session)
            flushed = true
        }
        session.beforeAppend = { entry ->
            if (flushed) {
                fs.appendFileSync(target, "$entry\n")
            } else if (entry.isConversation) {
                writeNew(target, session, entry)
                flushed = true
            }
        }
        path = target
    }
}
