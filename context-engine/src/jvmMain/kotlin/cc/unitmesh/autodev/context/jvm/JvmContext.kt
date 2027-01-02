package cc.unitmesh.autodev.context.jvm

import cc.unitmesh.autodev.context.CommitRecord
import cc.unitmesh.autodev.context.ContextEngine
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

class JvmWorkspaceSnapshot(private val root: Path) : ContextWorkspace {
    private val real = root.toRealPath()

    override fun files(): List<SourceFile> {
        val collected = mutableListOf<SourceFile>()
        Files.walkFileTree(real, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                val name = dir.fileName?.toString().orEmpty()
                return if (dir != real && (name.startsWith(".") || name in SKIP)) FileVisitResult.SKIP_SUBTREE
                else FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!attrs.isRegularFile || attrs.size() > 1_000_000) return FileVisitResult.CONTINUE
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
        val format = "COMMIT%x1f%H%x1f%P%x1f%cI%x1f%s%x1f%b%x1e"
        val raw = git(real, "log", "-n", limit.toString(), "--pretty=format:$format", "--numstat") ?: return emptyList()
        return parseLog(raw)
    }
}

class JvmFileMemoryStore(private val file: Path) : MemoryStore {
    private val inner = InMemoryMemoryStore()

    init {
        if (Files.isRegularFile(file)) {
            val records = JSON.decodeFromString<List<StoredMemory>>(file.readText())
            inner.replaceAll(records.map { it.toRecord() })
        }
    }

    override fun list(): List<MemoryRecord> = inner.list()

    override fun store(content: String, kind: MemoryKind, files: List<String>, symbols: List<String>): MemoryRecord {
        val record = inner.store(content, kind, files, symbols)
        persist()
        return record
    }

    override fun review(id: Long, approve: Boolean): MemoryRecord {
        val record = inner.review(id, approve)
        persist()
        return record
    }

    private fun persist() {
        file.parent?.let { Files.createDirectories(it) }
        Files.writeString(file, JSON.encodeToString(inner.list().map { StoredMemory.from(it) }))
    }
}

fun openJvmContextEngine(
    root: Path,
    memoryFile: Path? = null,
    workspaceName: String = root.toAbsolutePath().normalize().toString(),
): ContextEngine {
    val memory = memoryFile?.let { JvmFileMemoryStore(it) } ?: InMemoryMemoryStore()
    return ContextEngine(JvmWorkspaceSnapshot(root), JvmGitHistory(root), memory, workspaceName)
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
    for (block in raw.split('\u001e')) {
        val text = block.trim()
        if (text.isEmpty()) continue
        val parts = text.split('\u001f')
        if (parts.size < 6 || parts[0].trim() != "COMMIT") continue
        val rest = parts[5]
        val bodyAndStat = rest.split('\n')
        val body = bodyAndStat.takeWhile { line -> !STAT.matches(line.trim()) }.joinToString("\n").trim()
        var insertions = 0
        var deletions = 0
        val files = mutableListOf<String>()
        for (line in bodyAndStat) {
            val match = STAT.matchEntire(line.trim()) ?: continue
            insertions += match.groupValues[1].toIntOrNull() ?: 0
            deletions += match.groupValues[2].toIntOrNull() ?: 0
            files += match.groupValues[3]
        }
        commits += CommitRecord(
            sha = parts[1].trim(),
            parent = parts[2].trim().split(' ').firstOrNull()?.ifEmpty { null },
            time = parts[3].trim(),
            subject = parts[4].trim(),
            body = body,
            files = files,
            insertions = insertions,
            deletions = deletions,
        )
    }
    return commits
}

private val STAT = Regex("""(\d+|-)\t(\d+|-)\t(.+)""")

private fun git(root: Path, vararg args: String): String? {
    return try {
        val process = ProcessBuilder(listOf("git", "-C", root.toString()) + args)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return null
        }
        if (process.exitValue() != 0) null else output
    } catch (_: Exception) {
        null
    }
}
