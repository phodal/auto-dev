package cc.unitmesh.autodev.coding.nodeprocess

import cc.unitmesh.autodev.coding.nodefiles.Candidate
import cc.unitmesh.autodev.coding.nodefiles.awaitNode
import cc.unitmesh.autodev.coding.tools.*
import kotlin.js.json

private class Target(val path: String, val directory: Boolean, val candidate: Candidate)

internal fun relativizeFindResultPath(resultPath: String, searchPath: String, path: dynamic): String {
    val windows = path.sep == "\\"
    val directory = resultPath.endsWith('/') || (windows && resultPath.endsWith('\\'))
    val relative: String = if (path.isAbsolute(resultPath) == true) path.relative(searchPath, resultPath) else resultPath
    val normalized = if (windows) relative.replace('\\', '/') else relative
    return if (directory) normalized.trimEnd('/') + "/" else normalized
}

internal class NodeSearch(private val call: NodeCall) : SearchOperations, FindLimitHints {
    override val verboseFindLimit: Boolean get() = ops == null
    private val workspace = call.workspace
    private val pathApi = workspace.path
    private val fs = workspace.fs.promises
    private val ops = call.ops

    private suspend fun lookup(path: String, context: OperationContext, grep: Boolean = false): Target {
        val candidates = workspace.candidates(path, call.ctx, false)
        for (file in candidates) {
            context.checkActive()
            val target = workspace.checked(file)
            try {
                val directory = when {
                    ops == null -> {
                        val stat = awaitNode(fs.stat(target))
                        require(stat.isDirectory() == true || stat.isFile() == true) { "Invalid search target: $path" }
                        stat.isDirectory() as Boolean
                    }
                    grep -> awaitNode(ops.isDirectory(target)) as Boolean
                    else -> {
                        val exists = awaitNode(ops.exists(target))
                        if (exists != true) continue
                        true
                    }
                }
                context.checkActive()
                return Target(target, directory, file)
            } catch (failure: dynamic) {
                context.checkActive()
                if (failure?.code != "ENOENT") {
                    val reason = failure?.message as? String ?: failure.toString()
                    error("Could not check ${file.absolute}: $reason")
                }
            }
        }
        error("Path not found: " + candidates.first().absolute)
    }

    override suspend fun list(path: String, context: OperationContext): List<DirectoryEntry> {
        val target = lookup(path, context)
        val dir = target.path
        val stat = if (ops != null) awaitNode(ops.stat(dir)) else null
        require(target.directory && (ops == null || stat.isDirectory() == true)) {
            "Not a directory: $dir"
        }
        context.checkActive()
        if (ops == null) {
            val entries = awaitNode(fs.readdir(dir, json("withFileTypes" to true)))
            return List(entries.length as Int) { DirectoryEntry(entries[it].name, entries[it].isDirectory()) }
        }
        val entries = awaitNode(ops.readdir(dir)).unsafeCast<Array<String>>()
        return entries.mapNotNull { name ->
            context.checkActive()
            try {
                val child = awaitNode(ops.stat(pathApi.join(dir, name)))
                DirectoryEntry(name, child.isDirectory())
            } catch (_: dynamic) {
                context.checkActive()
                null
            }
        }
    }

    private fun relative(root: String, name: String): String {
        val value: String = pathApi.relative(root, pathApi.resolve(root, name))
        return if (pathApi.sep == "\\") value.replace('\\', '/') else value
    }

    // Positive rg --glob rules override .gitignore. Filter the already ignored stream instead.
    private fun matches(file: String, pattern: String): Boolean {
        val glob = pattern.removePrefix("./")
        val candidate = if ('/' in glob) file else file.substringAfterLast('/')
        return pathApi.matchesGlob(candidate, glob)
    }

    // Keep repository discovery inside the factory's grant, even with a per-call cwd.
    private suspend fun insideRepository(root: String, context: OperationContext): Boolean {
        val base = workspace.checked(workspace.candidates(".", null, false).first())
        val prefix: String = pathApi.join(base, pathApi.sep)
        var dir = root
        while (dir == base || dir.startsWith(prefix)) {
            context.checkActive()
            val marker: String = pathApi.join(dir, ".git")
            val exists = if (call.options?.pathExists != null) {
                val lookup = awaitNode(call.options.pathExists(marker))
                lookup == true
            } else try {
                awaitNode(fs.lstat(marker))
                true
            } catch (failure: dynamic) {
                if (failure?.code != "ENOENT") throw failure
                false
            }
            context.checkActive()
            if (exists) return true
            if (dir == base) break
            dir = pathApi.dirname(dir)
        }
        return false
    }

    override suspend fun find(
        path: String, pattern: String, maxResults: Int, context: OperationContext
    ): List<String> {
        val files = mutableListOf<String>()
        visitFind(path, pattern, maxResults, context) { files.add(it); true }
        return files
    }

    override suspend fun visitFind(
        path: String, pattern: String, maxResults: Int, context: OperationContext,
        visit: suspend (String) -> Boolean
    ) {
        val target = lookup(path, context)
        val root = target.path
        if (ops != null) {
            val options = json("ignore" to arrayOf("**/node_modules/**", "**/.git/**"), "limit" to maxResults)
            val files = awaitNode(ops.glob(pattern, root, options))
            context.checkActive()
            val count = minOf(maxResults, files.length as Int)
            for (index in 0 until count) {
                context.checkActive()
                if (!visit(relativizeFindResultPath(files[index], root, pathApi))) return
            }
            return
        }
        require(target.directory) { "Not a directory: $root" }
        val windows = pathApi.sep == "\\"
        val glob = FindGlob(pattern, target.candidate.absolute, windows)
        val requireGit = insideRepository(root, context)
        workspace.checked(target.candidate)
        var matched = 0
        // Sort during traversal so a limited search returns a stable prefix without buffering all files.
        val args = listOf("--files", "--null", "--sort=path", "--", ".")
        rg(context, root, args, '\u0000', requireGit) { name ->
            val file = (if (windows) name.replace('\\', '/') else name).removePrefix("./")
            if (glob.matches(file)) {
                matched++
                if (!visit(file)) return@rg false
            }
            matched < maxResults
        }
    }

    private fun decode(field: dynamic): String = field.text as? String ?: call.host.fromBase64(field.bytes)

    override suspend fun grep(
        path: String, query: GrepQuery, maxResults: Int, context: OperationContext
    ): List<GrepLine> {
        val lines = mutableListOf<GrepLine>()
        visitGrep(path, query, maxResults, context) { lines.add(it); true }
        return lines
    }

    override suspend fun visitGrep(
        path: String, query: GrepQuery, maxResults: Int, context: OperationContext,
        visit: suspend (GrepLine) -> Boolean
    ) {
        val target = lookup(path, context, grep = true)
        val root: String = if (target.directory) target.path else pathApi.dirname(target.path)
        val args = buildList {
            add("--json")
            add("--line-number")
            if (query.ignoreCase) add("--ignore-case")
            if (query.literal) add("--fixed-strings")
            if (query.contextLines > 0) add("--context=${query.contextLines}")
            add("--")
            add(query.pattern)
            add(if (target.directory) "." else "./" + pathApi.basename(target.path))
        }
        var count = 0
        var selectedPath: String? = null
        var selectedLine = 0
        rg(context, root, args, '\n') { record ->
            val event = JSON.parse<dynamic>(record)
            val hit = event.type == "match"
            if (!hit && event.type != "context") return@rg true
            val data = event.data
            val file = relative(root, decode(data.path))
            val glob = query.glob
            if (!glob.isNullOrEmpty() && matches(file, glob.removePrefix("!")) == glob.startsWith('!')) {
                return@rg true
            }
            // The extra match is only a lookahead. Keep the last selected match's context window.
            val text = sliceHead(decode(data.lines).trimEnd('\r', '\n'), GREP_MAX_LINE_LENGTH + 2)
            val line = GrepLine(file, data.line_number, text, hit)
            if (!visit(line)) return@rg false
            if (hit) {
                count++
                if (count == maxResults - 1) {
                    selectedPath = file
                    selectedLine = line.lineNumber
                }
            }
            if (count < maxResults) return@rg true
            val anchor = selectedPath ?: return@rg false
            file == anchor && line.lineNumber - selectedLine <= query.contextLines
        }
    }

    private suspend fun rg(
        context: OperationContext, cwd: String, args: List<String>, delimiter: Char,
        requireGit: Boolean = false, record: suspend (String) -> Boolean
    ) {
        val gitFlag = if (requireGit) "--require-git" else "--no-require-git"
        val flags = listOf("--no-config", "--hidden", gitFlag, "--threads=1", "--glob=!.git")
        val pending = StringBuilder()
        var errors = ""
        var stopped = false
        val code = call.runChild(context, "rg", (flags + args).toTypedArray(), cwd, call.environment()) { text, stderr ->
            if (stderr) {
                errors += text.take(4096 - errors.length)
                return@runChild true
            }
            var start = 0
            while (start < text.length) {
                val end = text.indexOf(delimiter, start)
                pending.appendRange(text, start, if (end < 0) text.length else end)
                check(pending.length <= 8 * 1024 * 1024) { "ripgrep record exceeds 8 MiB" }
                if (end < 0) break
                stopped = !record(pending.toString())
                pending.clear()
                if (stopped) return@runChild false
                start = end + 1
            }
            true
        }
        check(stopped || code == 0 || code == 1) { "rg exited with code $code: " + errors.trim() }
    }
}
