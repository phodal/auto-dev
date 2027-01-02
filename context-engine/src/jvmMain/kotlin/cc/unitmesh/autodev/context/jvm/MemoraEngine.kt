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

    override fun recall(request: MemoryRecallRequest): MemoryRecallResult {
        val decoded = MEMORA_JSON.decodeFromString<MemoryRecallResult>(recallText(request))
        val limit = request.limit ?: return decoded
        if (limit < 1) throw ContextEngineException("limit 须为正数")
        val selected = decoded.selected.take(limit)
        return decoded.copy(selected = selected)
    }

    override fun inspect(request: MemoryRecallRequest): MemoryRecallResult = recall(request)

    override fun simulate(request: MemoryRecallRequest, trial: List<Long>): RecallInspection {
        if (trial.isNotEmpty()) throw ContextEngineException("Memora 路径不支持试算")
        val actual = recall(request)
        return RecallInspection(actual, actual)
    }

    override fun assemble(request: TaskContextRequest): TaskContext =
        MEMORA_JSON.decodeFromString(assembleText(request))

    override fun assembleText(request: TaskContextRequest): String {
        if (request.files.isNotEmpty() || request.symbols.isNotEmpty()) {
            throw ContextEngineException("Memora 路径不支持 files 或 symbols 提示")
        }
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
        return runCaptured(args, 120)
    }

    fun head(): String? {
        val output = runCatching { runCaptured(listOf("git", "-C", root.toString(), "rev-parse", "HEAD"), 15) }.getOrNull()?.trim()
        return output?.ifEmpty { null }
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
        return MEMORA_JSON.decodeFromString<List<MemoraMemoryRow>>(raw).map { row ->
            MemoryRecord(row.id, kindOf(row.kind), row.content, stateOf(row.state))
        }
    }

    override fun store(content: String, kind: MemoryKind, files: List<String>, symbols: List<String>): MemoryRecord {
        requireSqlite()
        if (files.isEmpty() && symbols.isNotEmpty()) throw ContextEngineException("Memora 路径需要文件锚点")
        val id = engine.call("store", content, "--kind", memoraKind(kind)).trim().toLong()
        files.forEachIndexed { index, path ->
            val args = mutableListOf("locus", id.toString(), "--path", path)
            symbols.getOrNull(index)?.takeIf { it.isNotBlank() }?.let { args += listOf("--symbol", it) }
            engine.call(*args.toTypedArray())
        }
        return MemoryRecord(id, kind, content.trim(), MemoryState.PENDING, files, symbols)
    }

    override fun review(id: Long, approve: Boolean): MemoryRecord {
        requireSqlite()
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

private fun requireSqlite() {
    val found = System.getenv("PATH").orEmpty().split(java.io.File.pathSeparator).any { dir ->
        dir.isNotBlank() && Files.isRegularFile(Path.of(dir, "sqlite3"))
    }
    if (!found) throw ContextEngineException("找不到 sqlite3，无法读取 Memora 记忆库")
}

private fun sqlite(db: Path, sql: String): String = runCaptured(listOf("sqlite3", "-json", db.toString(), sql), 15)

private fun runCaptured(command: List<String>, timeoutSeconds: Long): String {
    val process = ProcessBuilder(command).redirectErrorStream(true).start()
    val output = StringBuilder()
    val reader = Thread {
        process.inputStream.bufferedReader().use { stream ->
            stream.forEachLine { line -> output.append(line).append('\n') }
        }
    }
    reader.start()
    if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        reader.join(1_000)
        throw ContextEngineException("进程超时")
    }
    reader.join(1_000)
    val text = output.toString()
    if (process.exitValue() != 0) throw ContextEngineException(text.trim().ifEmpty { "进程退出 ${process.exitValue()}" })
    return text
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
private data class MemoraMemoryRow(val id: Long, val kind: String, val content: String, val state: String)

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
