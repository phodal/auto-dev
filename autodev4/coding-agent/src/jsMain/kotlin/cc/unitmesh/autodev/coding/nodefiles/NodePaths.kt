package cc.unitmesh.autodev.coding.nodefiles

import cc.unitmesh.autodev.coding.tools.FileMutationQueue
import kotlin.js.json

private val spaces = Regex("[\u00a0\u2000-\u200a\u202f\u205f\u3000]")
private val clockSuffix = Regex(" (AM|PM)\\.", RegexOption.IGNORE_CASE)

private fun spellings(name: String): Set<String> = buildSet {
    for (form in listOf(name, name.replace(spaces, " "))) {
        val nfd: String = form.asDynamic().normalize("NFD")
        add(form)
        add(form.replace(clockSuffix) { "\u202f" + it.value.drop(1) })
        add(nfd)
        add(form.replace('\'', '\u2019'))
        add(nfd.replace('\'', '\u2019'))
    }
}

internal class NodeFiles(val host: dynamic) {
    val fs: dynamic = host.fs
    val path: dynamic = host.path
    val queue = FileMutationQueue()

    fun expand(name: String): String = when {
        name.startsWith("file://") -> host.fileURLToPath(name)
        name == "~" -> host.homedir()
        name.startsWith("~/") || (path.sep == "\\" && name.startsWith("~\\")) ->
            path.join(host.homedir(), name.drop(2))
        else -> name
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

internal class Workspace(val node: NodeFiles, cwd: String, val ops: dynamic, private val remoteRead: Boolean) {
    val fs: dynamic = node.fs
    val path: dynamic = node.path
    private val base: String = path.resolve(node.expand(cwd))
    private val root: String = if (remoteRead) base else fs.realpathSync.native(base)
    private val identity: dynamic = if (remoteRead) null else fs.statSync(root)

    init {
        require(remoteRead || identity.isDirectory() == true) { "Expected workspace directory: $cwd" }
    }

    fun candidates(name: String, context: dynamic, write: Boolean): List<Candidate> {
        require(name.isNotEmpty() && '\u0000' !in name) { "Invalid file path" }
        val dir = (context?.cwd as? String)?.takeIf { it.isNotEmpty() }?.let(node::expand) ?: base
        val forms = if (write) setOf(name) else spellings(name)
        return forms.mapIndexed { i, shown ->
            val absolute: String = path.resolve(base, dir, node.expand(shown))
            Candidate(shown, absolute, if (remoteRead) absolute else node.binding(absolute, i > 0))
        }.distinctBy { it.absolute }
    }

    // Neither a per-call cwd nor a link replacement can widen the factory's grant.
    fun checked(file: Candidate, mutation: Boolean = false): String {
        check(!remoteRead || !mutation)
        if (remoteRead) return file.absolute
        val real = node.canonical(file.absolute)
        val relative: String = path.relative(root, real)
        require(relative != ".." && !relative.startsWith(".." + path.sep) && path.isAbsolute(relative) == false) {
            "Outside authorized workspace: " + file.shown
        }
        require(!mutation || relative.isNotEmpty()) { "Cannot replace the workspace directory" }
        val now = fs.statSync(root)
        check(now.dev == identity.dev && now.ino == identity.ino && real == file.bound) {
            "File binding changed: " + file.shown
        }
        return real
    }

    suspend fun lookup(files: List<Candidate>, signal: dynamic, edit: Boolean): Candidate {
        for (file in files) {
            checkAbort(signal)
            val target = checked(file)
            try {
                if (ops != null) awaitNode(ops.access(target))
                else {
                    val mode: Int = fs.constants.R_OK
                    awaitNode(fs.promises.access(target, if (edit) mode or (fs.constants.W_OK as Int) else mode))
                }
                checkAbort(signal)
                return file
            } catch (failure: dynamic) {
                checkAbort(signal)
                val missing = failure?.code == "ENOENT"
                if (missing && file != files.last()) continue
                if (!edit) throw failure
                val shown = if (missing) files.first().shown else file.shown
                val reason = if (failure?.code != null) "Error code: " + failure.code else failure.toString()
                error("Could not edit file: $shown. $reason.")
            }
        }
        error("Missing file path")
    }
}
