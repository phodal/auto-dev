@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.session

import kotlin.js.Date
import kotlin.js.Promise
import kotlin.js.json
import kotlinx.coroutines.*

private data class Candidate(val path: String, val mtime: Double)

private fun candidates(directory: String): List<Candidate> {
    val fs = host()
    val names = try {
        fs.readdirSync(directory).unsafeCast<Array<String>>()
    } catch (_: dynamic) {
        return emptyList()
    }
    return names.filter { it.endsWith(".jsonl") }.mapNotNull { name ->
        val path = joined(directory, name)
        try {
            val stat = fs.statSync(path)
            if (stat.isFile() == true) Candidate(path, stat.mtimeMs as Double) else null
        } catch (_: dynamic) {
            null
        }
    }
}

private fun discover(dir: String, cwd: String?, id: String? = null): String? {
    val files = candidates(dir)
    for (file in if (id == null) files.sortedByDescending { it.mtime } else files) {
        val header = try {
            readSession(file.path, headerOnly = true).firstOrNull()
        } catch (_: dynamic) {
            null
        } ?: continue
        if ((id == null || header.entryId == id) && matchesCwd(header.storedCwd(), cwd)) return file.path
    }
    return null
}

@JsExport
fun jsFindMostRecentSession(sessionDir: String, cwd: dynamic = undefined): String? =
    discover(resolvePath(sessionDir), (cwd as? String)?.takeIf { it.isNotEmpty() }?.let(::resolvePath))

@JsExport
fun jsSessionFindById(cwd: String, id: String, sessionDir: dynamic = undefined): dynamic {
    val project = resolvePath(cwd)
    val file = sessionStorage(project, sessionDir as? String)
    return discover(requireNotNull(file.directory), project.takeIf { file.customDirectory != null }, id) ?: undefined
}

@JsExport
fun jsSessionContinueRecent(cwd: String, sessionDir: dynamic = undefined): JsSessionManager {
    val project = resolvePath(cwd)
    val file = sessionStorage(project, sessionDir as? String)
    val path = discover(requireNotNull(file.directory), project.takeIf { file.customDirectory != null })
    val session = if (path == null) SessionManager.inMemory(project) else openSession(path, project)
    return JsSessionManager(session, file, path)
}

private suspend fun awaitFile(value: Promise<dynamic>): dynamic = value.await()

private suspend fun sessionInfo(file: Candidate, cwd: String?, signal: dynamic): kotlin.js.Json? {
    val summary = SessionSummary()
    val size = 64 * 1024
    val lines = SessionLines(size, consume = summary::accept)
    val handle = awaitFile(host().promises.open(file.path, "r"))
    try {
        while (true) {
            signal?.throwIfAborted()
            val result = awaitFile(handle.read(lines.buffer, 0, size, null))
            val count = result.bytesRead as Int
            if (count == 0) {
                lines.finish()
                break
            }
            if (!lines.read(count)) return null
        }
    } finally {
        awaitFile(handle.close())
    }
    val header = lines.header ?: return null
    if (!matchesCwd(header.storedCwd(), cwd)) return null
    val created = Date(header.text("timestamp").orEmpty())
    val modified = when {
        summary.lastActivity > 0 -> Date(summary.lastActivity.toDouble())
        created.getTime().isFinite() -> created
        else -> Date(file.mtime)
    }
    return json(
        "path" to file.path, "id" to header.entryId, "cwd" to header.storedCwd().orEmpty(),
        "name" to (summary.name ?: undefined), "parentSessionPath" to (header.text("parentSession") ?: undefined),
        "created" to created, "modified" to modified, "messageCount" to summary.messageCount,
        "firstMessage" to (summary.firstMessage ?: "(no messages)"), "allMessagesText" to summary.allMessagesText,
    )
}

private suspend fun allCandidates(signal: dynamic): List<Candidate> {
    val root = sessionsRoot()
    val dirs = try {
        awaitFile(host().promises.readdir(root, json("withFileTypes" to true))).unsafeCast<Array<dynamic>>()
    } catch (_: dynamic) {
        return emptyList()
    }
    val files = mutableListOf<Candidate>()
    for (dir in dirs) {
        signal?.throwIfAborted()
        if (dir.isDirectory() == true || dir.isSymbolicLink() == true) {
            files.addAll(candidates(joined(root, dir.name as String)))
        }
    }
    return files.sortedWith(compareByDescending<Candidate> { it.mtime }.thenByDescending { it.path })
}

private fun listSessions(
    project: String?, directory: String?, progress: dynamic, signal: dynamic,
): Promise<dynamic> = CoroutineScope(Dispatchers.Default).promise {
    signal?.throwIfAborted()
    val storage = project?.let { sessionStorage(it, directory) }
    val cwd = project?.takeIf { storage?.customDirectory != null }
    val dir = storage?.directory ?: directory?.let(::resolvePath)
    val files = if (dir == null) allCandidates(signal) else candidates(dir).sortedByDescending { it.path }
    val interval = if (dir == null) 100 else 10
    val sessions = mutableListOf<kotlin.js.Json>()
    fun sorted() = sessions.sortedByDescending { (it["modified"] as Date).getTime() }.toTypedArray()
    for ((index, file) in files.withIndex()) {
        signal?.throwIfAborted()
        val info = try {
            sessionInfo(file, cwd, signal)
        } catch (_: dynamic) {
            null
        }
        signal?.throwIfAborted()
        if (info != null) sessions.add(info)
        if (progress != null) {
            val loaded = index + 1
            val publish = loaded == 1 || loaded % interval == 0 || loaded == files.size
            progress(loaded, files.size, if (publish) sorted() else undefined)
        }
    }
    signal?.throwIfAborted()
    sorted()
}

@JsExport
fun jsSessionList(
    cwd: String, sessionDir: dynamic = undefined, onProgress: dynamic = undefined, signal: dynamic = undefined,
): Promise<dynamic> = listSessions(resolvePath(cwd), sessionDir as? String, onProgress, signal)

@JsExport
fun jsSessionListAll(
    sessionDirOrProgress: dynamic = undefined, progressOrSignal: dynamic = undefined, signal: dynamic = undefined,
): Promise<dynamic> {
    val progress = when {
        jsTypeOf(sessionDirOrProgress) == "function" -> sessionDirOrProgress
        jsTypeOf(progressOrSignal) == "function" -> progressOrSignal
        else -> null
    }
    val abort = if (jsTypeOf(progressOrSignal) == "function") signal else progressOrSignal ?: signal
    return listSessions(null, sessionDirOrProgress as? String, progress, abort)
}
