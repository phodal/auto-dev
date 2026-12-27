package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.coding.tools.DirectoryEntry
import cc.unitmesh.autodev.coding.tools.FindGlob
import cc.unitmesh.autodev.coding.tools.GrepLine
import cc.unitmesh.autodev.coding.tools.GrepQuery
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.coding.tools.SearchOperations
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64

class JvmSearchOperations(root: Path) : SearchOperations {
    private val paths = JvmWorkspace(root, JvmWorkspace.Access.SEARCH)
    private val workspace = paths.real

    override suspend fun list(path: String, context: OperationContext): List<DirectoryEntry> = withContext(Dispatchers.IO) {
        val result = mutableListOf<DirectoryEntry>()
        walk(resolve(path, context), context, recursive = false) { file, directory ->
            result.add(DirectoryEntry(file.fileName.toString(), directory))
        }
        result.sortedBy { it.name.lowercase() }
    }

    override suspend fun find(
        path: String, pattern: String, maxResults: Int, context: OperationContext
    ): List<String> {
        val result = mutableListOf<String>()
        visitFind(path, pattern, maxResults, context) { result.add(it); true }
        return result
    }

    override suspend fun visitFind(
        path: String, pattern: String, maxResults: Int, context: OperationContext,
        visit: suspend (String) -> Boolean
    ) = withContext(Dispatchers.IO) {
        val target = resolve(path, context)
        val windows = target.fileSystem.separator == "\\"
        val filter = FindGlob(pattern, target.toString(), windows)
        var matched = 0
        if (maxResults > 0) walk(target, context) { file, _ ->
            val name = if (windows) file.toString().replace('\\', '/') else file.toString()
            if (filter.matches(name)) {
                matched++
                if (!visit(name)) return@walk false
            }
            matched < maxResults
        }
    }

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
    ) = withContext(Dispatchers.IO) {
        val target = resolve(path, context)
        require(query.contextLines >= 0)
        if (maxResults <= 0) return@withContext
        val output = GrepOutput(maxResults, query.contextLines, visit)
        val rg = System.getenv("PATH").orEmpty().split(':').map { Path.of(it).resolve("rg") }
            .firstOrNull { it.isAbsolute && Files.isRegularFile(it) && Files.isExecutable(it) }
            ?: throw UnsupportedOperationException("grep requires ripgrep (rg) on PATH")
        val args = buildList {
            addAll(listOf(rg.toString(), "--no-config", "--no-ignore", "--json", "--line-number", "--threads=1"))
            if (query.ignoreCase) add("--ignore-case")
            if (query.literal) add("--fixed-strings")
            if (query.contextLines > 0) add("--context=${query.contextLines}")
            add("--")
            add(query.pattern)
        }
        val pattern = query.glob.orEmpty()
        val filter = pattern.takeIf { it.isNotEmpty() }?.let { glob(it.removePrefix("!")) }
        val files = mutableListOf<String>()
        var size = 0
        val cwd = if (Files.isDirectory(target, NOFOLLOW_LINKS)) target else target.parent

        suspend fun flush(): Boolean {
            if (files.isEmpty()) return true
            // rg follows explicit symlink arguments. Recheck after accumulating the batch.
            for (name in files) {
                context.checkActive()
                val file = cwd.resolve(name).normalize()
                require(Files.isRegularFile(file, NOFOLLOW_LINKS) && file.toRealPath() == file) {
                    "Search file changed or became a symbolic link: $name"
                }
            }
            val code = ProcessBuilder(args + files).directory(cwd.toFile()).runLocal(context, output::accept)
            files.clear()
            size = 0
            return code != null
        }

        // Explicit paths bypass rg ignore rules. Apply the same traversal as find
        // before batching files, and prefix even a file named "-" with "./".
        walk(target, context) { file, _ ->
            if (filter != null && filter.matches(file) == pattern.startsWith("!")) return@walk true
            val name = "./$file"
            files.add(name)
            size += name.toByteArray().size + 1
            (size < 65536 && files.size < 512) || flush()
        }
        flush()
    }

    private suspend fun resolve(path: String, context: OperationContext): Path {
        context.checkActive()
        return paths.resolve(path).toRealPath().also {
            require(it.startsWith(workspace)) { "Path outside workspace" }
        }
    }

    // A false return from visit stops traversal, including every enclosing directory.
    private suspend fun walk(
        target: Path, context: OperationContext, recursive: Boolean = true,
        visit: suspend (Path, Boolean) -> Boolean
    ) {
        context.checkActive()
        val directory = Files.isDirectory(target, NOFOLLOW_LINKS)
        require(directory || recursive && Files.isRegularFile(target, NOFOLLOW_LINKS)) { "Invalid search target" }
        var parent = workspace
        var inherited = emptyList<IgnoreRule>()
        if (target != workspace) for (part in workspace.relativize(target)) {
            inherited = inherited + rules(parent)
            parent = parent.resolve(part)
            if (inherited.ignored(parent, parent != target || directory)) return
        }
        if (!directory) {
            // A single file has no following sibling to skip.
            val _ = visit(target.fileName, false)
            return
        }

        suspend fun descend(dir: Path, outer: List<IgnoreRule>): Boolean {
            require(dir.toRealPath() == dir) { "Search directory changed or became a symbolic link" }
            val active = outer + rules(dir)
            Files.newDirectoryStream(dir).use { entries ->
                for (entry in entries) {
                    context.checkActive()
                    val name = entry.fileName
                    if (name.toString().equals(".git", ignoreCase = true) || paths.isPrivateConfig(name)) continue
                    val attr = Files.readAttributes(entry, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    if (!attr.isDirectory && !attr.isRegularFile) continue
                    if (active.ignored(entry, attr.isDirectory)) continue
                    if (recursive && attr.isDirectory) {
                        if (!descend(entry, active)) return false
                    } else if (!visit(target.relativize(entry), attr.isDirectory)) return false
                }
            }
            return true
        }
        descend(target, inherited)
    }

    private data class IgnoreRule(val base: Path, val matcher: PathMatcher, val dirs: Boolean, val ignore: Boolean)

    private fun List<IgnoreRule>.ignored(file: Path, directory: Boolean) =
        lastOrNull { (!it.dirs || directory) && it.matcher.matches(it.base.relativize(file)) }?.ignore == true

    private fun rules(dir: Path): List<IgnoreRule> {
        val file = dir.resolve(".gitignore")
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return emptyList()
        return Files.readAllLines(file).mapNotNull { line ->
            val rule = line.trimEnd()
            if (rule.isEmpty() || rule.startsWith('#')) return@mapNotNull null
            val pattern = rule.removePrefix("!").removeSuffix("/")
            IgnoreRule(dir, glob(pattern), rule.endsWith('/'), !rule.startsWith('!'))
        }
    }

    private fun glob(pattern: String): PathMatcher {
        val value = pattern.removePrefix("./")
        // Java NIO's **/ requires a slash. Git globs also match zero directories.
        val syntax = value.removePrefix("/").replace("**/", "{**/,}")
        val matcher = workspace.fileSystem.getPathMatcher("glob:$syntax")
        return if ('/' in value) matcher else PathMatcher { matcher.matches(it.fileName) }
    }
}

private const val MAX_RG_RECORD = 8 * 1024 * 1024

private class GrepOutput(
    private val limit: Int,
    private val context: Int,
    private val emit: suspend (GrepLine) -> Boolean
) {
    private val pending = StringBuilder()
    private var matches = 0
    private var end = 0L

    suspend fun accept(chunk: String): Boolean {
        var start = 0
        while (true) {
            val index = chunk.indexOf('\n', start)
            pending.append(chunk, start, if (index < 0) chunk.length else index)
            check(pending.length <= MAX_RG_RECORD) { "ripgrep record exceeds 8 MiB" }
            if (index < 0) return true
            val event = Json.parseToJsonElement(pending.toString()).jsonObject
            pending.clear()
            start = index + 1
            val type = event.getValue("type").jsonPrimitive.content
            if (type == "end" && matches >= limit) return false
            if (type != "match" && type != "context") continue
            val data = event.getValue("data").jsonObject
            val number = data.getValue("line_number").jsonPrimitive.int
            if (matches >= limit && number > end) return false
            val hit = type == "match" && matches < limit
            if (hit) {
                matches++
                if (matches == limit) end = number.toLong() + context
            }
            val text = data.text("lines").removeSuffix("\n").removeSuffix("\r")
            if (!emit(GrepLine(data.text("path").removePrefix("./"), number, text, hit))) return false
            if (matches >= limit && number >= end) return false
        }
    }

    private fun JsonObject.text(key: String): String {
        val field = getValue(key).jsonObject
        return field["text"]?.jsonPrimitive?.content
            ?: Base64.getDecoder().decode(field.getValue("bytes").jsonPrimitive.content).decodeToString()
    }
}
