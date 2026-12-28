package cc.unitmesh.autodev.coding.nodefiles

import cc.unitmesh.autodev.coding.paths.normalizeWindowsShellPath
import cc.unitmesh.autodev.coding.paths.parseJsFileUrl
import cc.unitmesh.autodev.coding.paths.readCandidates
import cc.unitmesh.autodev.coding.tools.FileMutationQueue
import kotlin.js.json
import kotlin.js.Promise
import kotlinx.coroutines.await

internal class NodeFiles(val host: dynamic) {
    val fs: dynamic = host.fs
    val path: dynamic = host.path
    val queue = FileMutationQueue()

    fun expand(name: String): String {
        val pathName = if (path.sep == "\\") normalizeWindowsShellPath(name) else name
        return when {
            pathName.startsWith("file://") -> host.fileURLToPath(pathName)
            pathName == "~" -> host.homedir()
            pathName.startsWith("~/") || (path.sep == "\\" && pathName.startsWith("~\\")) ->
                path.join(host.homedir(), pathName.drop(2))
            else -> pathName
        }
    }

    // Resolve the nearest existing ancestor for new files. A dangling link is an
    // existing directory entry, so realpath must fail rather than authorize its target.
    fun canonical(absolute: String): String {
        var parent = absolute
        while (fs.lstatSync(parent, json("throwIfNoEntry" to false)) == null) {
            val next: String = path.dirname(parent)
            check(next != parent) { "Cannot resolve $absolute" }
            parent = next
        }
        val real: String = fs.realpathSync.native(parent)
        return if (parent == absolute) real else path.join(real, path.relative(parent, absolute))
    }

    fun binding(absolute: String, alternative: Boolean): String = try {
        canonical(absolute)
    } catch (failure: dynamic) {
        if (!alternative && failure?.code != "ENOENT" && failure?.code != "ENOTDIR") throw failure
        absolute
    }

    fun key(bound: String) = if (host.platform() == "win32") bound.lowercase() else bound
}

internal data class Candidate(val shown: String, val absolute: String, val bound: String)

internal class Workspace(
    val node: NodeFiles, cwd: String, val ops: dynamic, remoteRead: Boolean,
    deferMissing: Boolean = false
) {
    val fs: dynamic = node.fs
    val path: dynamic = node.path
    // Explicit file/process operations are a remote adapter. Grep still searches locally.
    private val remote = ops != null && (remoteRead || jsTypeOf(ops.isDirectory) != "function")
    private val base: String = path.resolve(node.expand(cwd))
    // Bash reports a missing cwd on execute. A later directory cannot acquire this grant.
    private val missing = deferMissing && !remote && fs.existsSync(base) == false
    private val root: String = if (remote || missing) base else fs.realpathSync.native(base)
    private val identity: dynamic = if (remote || missing) null else fs.statSync(root)

    init {
        require(remote || missing || identity.isDirectory() == true) { "Expected workspace directory: $cwd" }
        check(!remoteRead || remote) { "Remote path access requires explicit operations" }
    }

    private fun place(shown: String, dir: String): String = path.resolve(base, dir, node.expand(shown))

    fun candidates(name: String, context: dynamic, write: Boolean): List<Candidate> {
        require(name.isNotEmpty() && '\u0000' !in name) { "Invalid file path" }
        val given = (context?.cwd as? String)?.takeIf { it.isNotEmpty() }
        val dir = if (given == null) base else path.resolve(base, node.expand(given))
        val spellings = if (write) listOf(name) else readCandidates(
            name,
            { place(it, dir) },
            { value -> value.asDynamic().normalize("NFD") as String },
            ::parseJsFileUrl,
        ).map { it.spelling }
        return spellings.mapIndexed { i, shown ->
            val absolute = place(shown, dir)
            Candidate(shown, absolute, if (remote) absolute else node.binding(absolute, i > 0))
        }.distinctBy { it.absolute }
    }

    // Neither a per-call cwd nor a link replacement can widen the factory's grant.
    fun checked(file: Candidate, mutation: Boolean = false): String {
        check(!missing) { "Working directory does not exist: $base\nCannot execute bash commands." }
        if (remote) return file.absolute
        val real = node.canonical(file.absolute)
        contain(real, file.shown, mutation)
        val now = fs.statSync(root)
        check(now.dev == identity.dev && now.ino == identity.ino && real == file.bound) {
            "File binding changed: " + file.shown
        }
        return real
    }

    private fun contain(real: String, shown: String, mutation: Boolean) {
        val relative: String = path.relative(root, real)
        require(relative != ".." && !relative.startsWith(".." + path.sep) && path.isAbsolute(relative) == false) {
            "Outside authorized workspace: $shown"
        }
        require(!mutation || relative.isNotEmpty()) { "Cannot replace the workspace directory" }
    }

    private fun present(absolute: String): Boolean =
        fs.lstatSync(absolute, json("throwIfNoEntry" to false)) != null

    private fun dangling(absolute: String): Boolean {
        val info = fs.lstatSync(absolute, json("throwIfNoEntry" to false)) ?: return false
        if (info.isSymbolicLink() != true) return false
        return try {
            fs.realpathSync.native(absolute)
            false
        } catch (failure: dynamic) {
            failure?.code == "ENOENT"
        }
    }

    // Authorize the directory entry itself. Do not follow a dangling link to a missing target.
    private fun containEntry(file: Candidate, mutation: Boolean) {
        val parent: String = node.canonical(path.dirname(file.absolute))
        contain(path.join(parent, path.basename(file.absolute)), file.shown, mutation)
    }

    private fun located(file: Candidate, mutation: Boolean = false): String = try {
        checked(file, mutation)
    } catch (failure: dynamic) {
        if (failure?.code == "ENOENT" && dangling(file.absolute)) {
            containEntry(file, mutation)
            file.absolute
        } else throw failure
    }

    private suspend fun access(target: String, write: Boolean) {
        if (ops != null) awaitNode(ops.access(target))
        else {
            val mode: Int = fs.constants.R_OK
            awaitNode(fs.promises.access(target, if (write) mode or (fs.constants.W_OK as Int) else mode))
        }
    }

    private fun editFailure(shown: String, failure: dynamic): Nothing {
        val reason = if (failure?.code != null) "Error code: " + failure.code else failure.toString()
        error("Could not edit file: $shown. $reason.")
    }

    // edit wraps lookup failures. write requires W_OK; preview keeps edit messages with read-only access.
    suspend fun lookup(
        files: List<Candidate>, signal: dynamic, edit: Boolean, write: Boolean = edit
    ): Candidate {
        // Yield so an abort issued right after the call is observed before any probe.
        Promise.resolve(Unit).await()
        checkAbort(signal)
        var chosen: Candidate? = if (ops == null && files.size == 1) files.first() else null
        var absence: dynamic = null
        if (chosen == null) {
            for (file in files) {
                checkAbort(signal)
                try {
                    if (ops != null) {
                        access(located(file), write)
                    } else {
                        val target = located(file)
                        awaitNode(fs.promises.lstat(target))
                    }
                    checkAbort(signal)
                    chosen = file
                    break
                } catch (failure: dynamic) {
                    checkAbort(signal)
                    if (failure?.code == "ENOENT" && (ops != null || !present(file.absolute))) {
                        if (absence == null) absence = failure
                        if (file != files.last()) continue
                    }
                    if (!edit) throw failure
                    val shown = if (failure?.code == "ENOENT" && chosen == null) files.first().shown else file.shown
                    editFailure(shown, failure)
                }
            }
        }
        val file = chosen ?: files.first()
        if (ops == null) {
            try {
                checkAbort(signal)
                access(located(file, mutation = write), write)
                checkAbort(signal)
            } catch (failure: dynamic) {
                checkAbort(signal)
                if (!edit) throw failure
                editFailure(file.shown, failure)
            }
        } else if (chosen == null) {
            if (!edit) throw absence ?: error("Missing file path")
            editFailure(files.first().shown, absence)
        }
        return file
    }
}
