package cc.unitmesh.autodev.context.jvm

import cc.unitmesh.autodev.context.CodeIndexSnapshot
import cc.unitmesh.autodev.context.ContextEngineException
import cc.unitmesh.autodev.context.ContextSession
import cc.unitmesh.autodev.context.EvidenceKind
import cc.unitmesh.autodev.context.MemoryKind
import cc.unitmesh.autodev.context.MemoryRecallRequest
import cc.unitmesh.autodev.context.MemoryRecallResult
import cc.unitmesh.autodev.context.MemoryRecord
import cc.unitmesh.autodev.context.MemoryState
import cc.unitmesh.autodev.context.MemoryStore
import cc.unitmesh.autodev.context.RecallInspection
import cc.unitmesh.autodev.context.SearchHit
import cc.unitmesh.autodev.context.SearchResult
import cc.unitmesh.autodev.context.TaskContext
import cc.unitmesh.autodev.context.TaskContextRequest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private val MEMORA_JSON = Json { ignoreUnknownKeys = true; isLenient = true }

/** Uses MEMORA_BIN only, so a memora on PATH does not silently change local tests. */
fun configuredMemoraBinary(env: Map<String, String> = System.getenv()): Path? {
    val configured = env["MEMORA_BIN"]?.takeIf { it.isNotBlank() } ?: return null
    val path = Path.of(configured)
    if (!Files.isRegularFile(path) || !Files.isExecutable(path)) {
        throw ContextEngineException("MEMORA_BIN 不是可执行文件")
    }
    return path.toAbsolutePath()
}

fun openMemoraContextEngine(
    binary: Path,
    root: Path,
    memoryFile: Path?,
    workspaceName: String,
): ContextSession {
    val real = root.toRealPath()
    val state = (memoryFile?.parent ?: real.resolve(".autodev-memora")).toAbsolutePath()
    Files.createDirectories(state)
    val home = state.resolve("memora-home")
    Files.createDirectories(home)
    val db = state.resolve("memora.db")
    return MemoraContextEngine(binary, real, db, home, workspaceName)
}

private class MemoraContextEngine(
    private val binary: Path,
    private val root: Path,
    private val db: Path,
    private val home: Path,
    private val workspaceName: String,
) : ContextSession {
    private val memory = MemoraMemoryStore(this, db)
    private var indexed = false

    override fun memoryStore(): MemoryStore = memory

    override fun index(): CodeIndexSnapshot {
        val report = MEMORA_JSON.decodeFromString<MemoraIndexReport>(call("code-index"))
        indexed = true
        return CodeIndexSnapshot(maxOf(report.updated, report.parsed), report.symbols, head())
    }

    override fun search(query: String, limit: Int): SearchResult {
        ensureIndex()
        if (limit !in 1..50) throw ContextEngineException("limit 须在 1..50")
        val result = MEMORA_JSON.decodeFromString<MemoraCodeResult>(call("code", query, "--limit", limit.toString()))
        return SearchResult(query, result.hits.mapIndexed { index, hit -> hit.toSearchHit(index) })
    }

    override fun recall(request: MemoryRecallRequest): MemoryRecallResult =
        MEMORA_JSON.decodeFromString(recallText(request))

    override fun inspect(request: MemoryRecallRequest): MemoryRecallResult = recall(request)

    override fun simulate(request: MemoryRecallRequest, trial: List<Long>): RecallInspection {
        val actual = recall(request)
        return RecallInspection(actual, actual)
    }

    override fun assemble(request: TaskContextRequest): TaskContext =
        MEMORA_JSON.decodeFromString(assembleText(request))

    override fun assembleText(request: TaskContextRequest): String {
        ensureIndex()
        val args = mutableListOf("task-context", request.query, "--intent", request.intent)
        request.budgetBytes?.let { args += listOf("--budget", it.toString()) }
        request.budgetTokens?.let { args += listOf("--budget-tokens", it.toString()) }
        return call(*args.toTypedArray()).trim()
    }

    override fun recallText(request: MemoryRecallRequest): String {
        val args = mutableListOf("recall", request.task, "--budget", request.budget.toString())
        request.files.forEach { args += listOf("--file", it) }
        request.symbols.forEach { args += listOf("--symbol", it) }
        return call(*args.toTypedArray()).trim()
    }

    fun call(vararg command: String): String {
        val args = mutableListOf(
            binary.toString(),
            "--db", db.toString(),
            "--home", home.toString(),
            "--project", root.toString(),
        )
        args += command
        val process = ProcessBuilder(args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw ContextEngineException("Memora 超时")
        }
        if (process.exitValue() != 0) {
            throw ContextEngineException(output.trim().ifEmpty { "Memora 退出 ${process.exitValue()}" })
        }
        return output
    }

    fun head(): String? {
        val process = ProcessBuilder("git", "-C", root.toString(), "rev-parse", "HEAD")
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText().trim()
        return if (process.waitFor() == 0) output.ifEmpty { null } else null
    }

    private fun ensureIndex() {
        if (!indexed) index()
    }
}

private class MemoraMemoryStore(
    private val engine: MemoraContextEngine,
    private val db: Path,
) : MemoryStore {
    override fun list(): List<MemoryRecord> {
        if (!Files.isRegularFile(db)) return emptyList()
        val raw = sqlite(db, "SELECT id, kind, content, state FROM memory ORDER BY id")
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence().filter { it.isNotBlank() }.map { line ->
            val parts = line.split('\t')
            MemoryRecord(
                id = parts[0].toLong(),
                kind = kindOf(parts[1]),
                content = parts[2],
                state = stateOf(parts[3]),
            )
        }.toList()
    }

    override fun store(content: String, kind: MemoryKind, files: List<String>, symbols: List<String>): MemoryRecord {
        val id = engine.call("store", content, "--kind", memoraKind(kind)).trim().toLong()
        files.zip(symbols.ifEmpty { List(files.size) { "" } }).forEach { (path, symbol) ->
            val args = mutableListOf("locus", id.toString(), "--path", path)
            if (symbol.isNotBlank()) args += listOf("--symbol", symbol)
            engine.call(*args.toTypedArray())
        }
        return list().first { it.id == id }
    }

    override fun review(id: Long, approve: Boolean): MemoryRecord {
        val current = list().firstOrNull { it.id == id } ?: throw ContextEngineException("未找到记忆 $id")
        val action = when {
            approve -> "approve"
            current.state == MemoryState.PENDING -> "reject"
            else -> "revoke"
        }
        engine.call("review", id.toString(), action)
        return list().first { it.id == id }
    }
}

private fun sqlite(db: Path, sql: String): String {
    val process = ProcessBuilder("sqlite3", "-separator", "\t", db.toString(), sql)
        .redirectErrorStream(true)
        .start()
    val output = process.inputStream.bufferedReader().readText()
    if (process.waitFor() != 0) throw ContextEngineException(output.trim().ifEmpty { "无法读取 Memora 记忆库" })
    return output
}

private fun memoraKind(kind: MemoryKind): String = when (kind) {
    MemoryKind.PROCEDURAL -> "procedural"
    MemoryKind.DECISION -> "decision"
    MemoryKind.CONSTRAINT -> "constraint"
    MemoryKind.FACT -> "semantic"
}

private fun kindOf(raw: String): MemoryKind = when (raw) {
    "decision" -> MemoryKind.DECISION
    "constraint" -> MemoryKind.CONSTRAINT
    "procedural" -> MemoryKind.PROCEDURAL
    else -> MemoryKind.FACT
}

private fun stateOf(raw: String): MemoryState = when (raw) {
    "active" -> MemoryState.ACTIVE
    "revoked", "rejected" -> MemoryState.REVOKED
    else -> MemoryState.PENDING
}

@Serializable
private data class MemoraIndexReport(val updated: Int = 0, val parsed: Int = 0, val symbols: Int = 0)

@Serializable
private data class MemoraCodeResult(val hits: List<MemoraHit> = emptyList())

@Serializable
private data class MemoraHit(
    val path: String,
    val name: String? = null,
    val start: Int = 1,
    val end: Int = 1,
    val snippet: String = "",
    val kind: String? = null,
) {
    fun toSearchHit(index: Int) = SearchHit(
        path = path,
        start = start,
        end = end,
        excerpt = snippet,
        symbol = name,
        kind = when {
            path.contains("test") -> EvidenceKind.TEST
            path.endsWith(".md") -> EvidenceKind.DOCUMENT
            else -> EvidenceKind.CODE
        },
        score = 1.0 / (index + 1),
        reason = kind ?: "memora",
    )
}
