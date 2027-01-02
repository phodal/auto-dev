package cc.unitmesh.autodev.context.jvm

import cc.unitmesh.autodev.context.CommitRecord
import cc.unitmesh.autodev.context.ContextEngine
import cc.unitmesh.autodev.context.ContextSession
import cc.unitmesh.autodev.context.ContextWorkspace
import cc.unitmesh.autodev.context.GitHistory
import cc.unitmesh.autodev.context.InMemoryMemoryStore
import cc.unitmesh.autodev.context.MemoryKind
import cc.unitmesh.autodev.context.MemoryRecord
import cc.unitmesh.autodev.context.MemoryState
import cc.unitmesh.autodev.context.MemoryStore
import cc.unitmesh.autodev.context.SourceFile
import cc.unitmesh.autodev.context.visiblePath
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText

private val JSON = Json { prettyPrint = true; ignoreUnknownKeys = true }

class JvmWorkspaceSnapshot(
    private val root: Path,
    private val exclude: Set<Path> = emptySet(),
) : ContextWorkspace {
    private val real = root.toRealPath()

    override fun files(): List<SourceFile> {
        // The memory file may be created after opening the engine or during a scan.
        // Resolve its parent too, so directory aliases still match an absent leaf.
        val excluded = exclude.mapTo(mutableSetOf()) { path ->
            val full = path.toAbsolutePath()
            runCatching { full.toRealPath() }.getOrElse {
                runCatching { full.parent.toRealPath().resolve(full.fileName) }.getOrElse { full.normalize() }
            }
        }
        val collected = mutableListOf<SourceFile>()
        Files.walkFileTree(real, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                val name = dir.fileName?.toString().orEmpty()
                return if (dir != real && ((name.startsWith(".") && name != ".github") || name in SKIP)) FileVisitResult.SKIP_SUBTREE
                else FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult {
                if (file == real) throw exc
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!attrs.isRegularFile || attrs.size() > 1_000_000) return FileVisitResult.CONTINUE
                val absolute = runCatching { file.toRealPath() }.getOrElse { file.toAbsolutePath().normalize() }
                if (absolute in excluded) return FileVisitResult.CONTINUE
                val relative = real.relativize(file).toString().replace('\\', '/')
                if (!visiblePath(relative)) return FileVisitResult.CONTINUE
                val text = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return FileVisitResult.CONTINUE
                collected += SourceFile(relative, text)
                return FileVisitResult.CONTINUE
            }
        })
        return collected
    }

    override fun head(): String? = git(real, "rev-parse", "HEAD")?.trim()?.ifEmpty { null }

    companion object {
        private val SKIP = setOf("build", "node_modules", "dist", "out", "target")
    }
}

class JvmGitHistory(private val root: Path) : GitHistory {
    private val real = root.toRealPath()

    override fun commits(limit: Int): List<CommitRecord> {
        val format = "COMMIT%x1f%H%x1f%P%x1f%cI%x1f%s%x1f%b"
        val raw = git(real, "-c", "core.quotepath=false", "log", "-n", limit.toString(), "--pretty=format:$format", "--numstat") ?: return emptyList()
        return parseLog(raw)
    }
}

class JvmFileMemoryStore(private val file: Path) : MemoryStore {
    private val inner = InMemoryMemoryStore()
    private val lockFile = file.resolveSibling(file.fileName.toString() + ".lock")

    init {
        locked { reload() }
    }

    override fun list(): List<MemoryRecord> = locked {
        reload()
        inner.list()
    }

    override fun store(content: String, kind: MemoryKind, files: List<String>, symbols: List<String>): MemoryRecord = locked {
        reload()
        val record = inner.store(content, kind, files, symbols)
        persist()
        record
    }

    override fun review(id: Long, approve: Boolean): MemoryRecord = locked {
        reload()
        val record = inner.review(id, approve)
        persist()
        record
    }

    private fun reload() {
        if (!Files.isRegularFile(file)) {
            inner.replaceAll(emptyList())
            return
        }
        val records = JSON.decodeFromString<List<StoredMemory>>(file.readText())
        inner.replaceAll(records.map { it.toRecord() })
    }

    private fun persist() {
        file.parent?.let { Files.createDirectories(it) }
        val tmp = file.resolveSibling(file.fileName.toString() + ".tmp")
        Files.writeString(tmp, JSON.encodeToString(inner.list().map { StoredMemory.from(it) }))
        try {
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun <T> locked(block: () -> T): T {
        file.parent?.let { Files.createDirectories(it) }
        val key = lockFile.toAbsolutePath().normalize().toString()
        val monitor = LOCKS.computeIfAbsent(key) { Any() }
        synchronized(monitor) {
            java.nio.channels.FileChannel.open(
                lockFile,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE,
            ).use { channel ->
                channel.lock().use { return block() }
            }
        }
    }

    companion object {
        private val LOCKS = java.util.concurrent.ConcurrentHashMap<String, Any>()
    }
}

fun openJvmContextEngine(
    root: Path,
    memoryFile: Path? = null,
    workspaceName: String = root.toAbsolutePath().normalize().toString(),
    allowMemora: Boolean = true,
): ContextSession {
    if (allowMemora) configuredMemoraBinary()?.let { binary ->
        return openMemoraContextEngine(binary, root, memoryFile, workspaceName)
    }
    val memory = memoryFile?.let { JvmFileMemoryStore(it) } ?: InMemoryMemoryStore()
    val exclude = memoryFile?.let { file ->
        setOf(
            file,
            file.resolveSibling(file.fileName.toString() + ".lock"),
            file.resolveSibling(file.fileName.toString() + ".tmp"),
        )
    }.orEmpty()
    return ContextEngine(JvmWorkspaceSnapshot(root, exclude), JvmGitHistory(root), memory, workspaceName)
}

@Serializable
private data class StoredMemory(
    val id: Long,
    val kind: String,
    val content: String,
    val state: String,
    val files: List<String> = emptyList(),
    val symbols: List<String> = emptyList(),
) {
    fun toRecord() = MemoryRecord(
        id, MemoryKind.valueOf(kind), content, MemoryState.valueOf(state), files, symbols,
    )

    companion object {
        fun from(record: MemoryRecord) = StoredMemory(
            record.id, record.kind.name, record.content, record.state.name, record.files, record.symbols,
        )
    }
}

internal fun parseLog(raw: String): List<CommitRecord> {
    val commits = mutableListOf<CommitRecord>()
    var sha = ""
    var parent: String? = null
    var time = ""
    var subject = ""
    val body = mutableListOf<String>()
    val files = mutableListOf<String>()
    var insertions = 0
    var deletions = 0
    var open = false
    fun flush() {
        if (!open) return
        commits += CommitRecord(sha, parent, time, subject, body.joinToString("\n").trim(), files.toList(), insertions, deletions)
        body.clear()
        files.clear()
        insertions = 0
        deletions = 0
        open = false
    }
    for (line in raw.split('\n')) {
        if (line.startsWith("COMMIT\u001f")) {
            flush()
            val parts = line.split('\u001f')
            if (parts.size < 6) continue
            sha = parts[1].trim()
            parent = parts[2].trim().split(' ').firstOrNull()?.ifEmpty { null }
            time = parts[3].trim()
            subject = parts[4].trim()
            if (parts[5].isNotEmpty()) body += parts[5]
            open = true
            continue
        }
        if (!open) continue
        val match = STAT.matchEntire(line.trim())
        if (match != null) {
            insertions += match.groupValues[1].toIntOrNull() ?: 0
            deletions += match.groupValues[2].toIntOrNull() ?: 0
            files += match.groupValues[3]
        } else if (files.isEmpty()) {
            body += line
        }
    }
    flush()
    return commits
}

private val STAT = Regex("""(\d+|-)\t(\d+|-)\t(.+)""")

private fun git(root: Path, vararg args: String): String? {
    return try {
        val process = ProcessBuilder(listOf("git", "-C", root.toString()) + args)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        val output = StringBuilder()
        val reader = Thread {
            process.inputStream.bufferedReader().use { stream ->
                stream.forEachLine { line -> output.append(line).append('\n') }
            }
        }
        reader.start()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1_000)
            return null
        }
        reader.join(1_000)
        if (process.exitValue() != 0) null else output.toString()
    } catch (_: Exception) {
        null
    }
}
