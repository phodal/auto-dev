package cc.unitmesh.autodev.coding.nodeprocess

import cc.unitmesh.autodev.coding.nodefiles.awaitNode
import cc.unitmesh.autodev.coding.tools.*
import kotlin.js.json

private class Target(val path: String, val directory: Boolean)

internal class NodeSearch(private val call: NodeCall) : SearchOperations {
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
                    awaitNode(ops.exists(target)) == true -> true
                    else -> continue
                }
                context.checkActive()
                return Target(target, directory)
            } catch (failure: dynamic) {
                context.checkActive()
                if (failure?.code != "ENOENT") throw failure
            }
        }
        error("Path not found: " + candidates.first().absolute)
    }

    override suspend fun list(path: String, context: OperationContext): List<DirectoryEntry> {
        val target = lookup(path, context)
        val dir = target.path
        require(target.directory && (ops == null || awaitNode(ops.stat(dir)).isDirectory() == true)) {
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
                DirectoryEntry(name, awaitNode(ops.stat(pathApi.join(dir, name))).isDirectory())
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

    override suspend fun find(
        path: String, pattern: String, maxResults: Int, context: OperationContext
    ): List<String> {
        val target = lookup(path, context)
        val root = target.path
        if (ops != null) {
            val options = json("ignore" to arrayOf("**/node_modules/**", "**/.git/**"), "limit" to maxResults)
            val files = awaitNode(ops.glob(pattern, root, options))
            context.checkActive()
            return List(minOf(maxResults, files.length as Int)) { relative(root, files[it]) }
        }
        require(target.directory) { "Not a directory: $root" }
        val files = mutableListOf<String>()
        var size = -1 // No separator after the last file.
        rg(context, root, listOf("--files", "--null", "--", "."), '\u0000') { name ->
            val file = relative(root, name)
            if (matches(file, pattern)) {
                files.add(file)
                size += file.length + 1
            }
            files.size < maxResults && size <= DEFAULT_MAX_BYTES
        }
        return files
    }

    private fun decode(field: dynamic): String = field.text as? String ?: call.host.fromBase64(field.bytes)

    override suspend fun grep(
        path: String, query: GrepQuery, maxResults: Int, context: OperationContext
    ): List<GrepLine> {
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
        val lines = mutableListOf<GrepLine>()
        var count = 0
        var size = 0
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
            // The extra match is only a lookahead. Context up to that match is already present.
            val text = sliceHead(decode(data.lines).trimEnd('\r', '\n'), GREP_MAX_LINE_LENGTH + 2)
            lines.add(GrepLine(file, data.line_number, text, hit))
            size += file.length + text.length + 1
            if (hit) count++
            count < maxResults && size <= DEFAULT_MAX_BYTES
        }
        return lines
    }

    private suspend fun rg(
        context: OperationContext, cwd: String, args: List<String>, delimiter: Char, record: (String) -> Boolean
    ) {
        val flags = listOf("--no-config", "--hidden", "--no-require-git", "--threads=1", "--glob=!.git")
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
