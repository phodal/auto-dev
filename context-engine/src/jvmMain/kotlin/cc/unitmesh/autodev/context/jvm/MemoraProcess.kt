package cc.unitmesh.autodev.context.jvm

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Locates the Memora CLI used for benchmark-identical retrieval. */
fun findMemoraBinary(env: Map<String, String> = System.getenv()): Path? {
    env["MEMORA_BIN"]?.takeIf { it.isNotBlank() }?.let { configured ->
        val path = Path.of(configured)
        if (Files.isRegularFile(path) && Files.isExecutable(path)) return path.toAbsolutePath()
    }
    val pathEnv = env["PATH"].orEmpty()
    for (dir in pathEnv.split(java.io.File.pathSeparator)) {
        if (dir.isBlank()) continue
        val candidate = Path.of(dir, "memora")
        if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return candidate.toAbsolutePath()
    }
    return null
}

fun memoraInvocation(args: List<String>): Boolean {
    val head = args.firstOrNull() ?: return false
    if (head == "memora") return true
    if (head in setOf("--db", "--home", "--project")) return true
    return head in MEMORA_COMMANDS && args.any { it == "--db" || it == "--project" || it == "--home" }
}

fun runMemora(
    args: List<String>,
    env: Map<String, String>,
    stdin: java.io.InputStream,
    stdout: java.io.OutputStream,
    stderr: java.io.OutputStream,
): Int {
    val binary = findMemoraBinary(env)
        ?: throw IllegalStateException("找不到 Memora。设置 MEMORA_BIN 或把 memora 放到 PATH。")
    val forwarded = if (args.firstOrNull() == "memora") args.drop(1) else args
    val process = ProcessBuilder(listOf(binary.toString()) + forwarded)
        .redirectInput(ProcessBuilder.Redirect.PIPE)
        .start()
    val input = Thread {
        try {
            stdin.copyTo(process.outputStream)
        } catch (_: Exception) {
        }
        try {
            process.outputStream.close()
        } catch (_: Exception) {
        }
    }
    val out = Thread { process.inputStream.copyTo(stdout) }
    val err = Thread { process.errorStream.copyTo(stderr) }
    input.isDaemon = true
    out.isDaemon = true
    err.isDaemon = true
    input.start()
    out.start()
    err.start()
    try {
        val finished = process.waitFor(30, TimeUnit.MINUTES)
        if (!finished) {
            process.destroyForcibly()
            throw IllegalStateException("Memora 超时")
        }
        input.join(1_000)
        out.join(5_000)
        err.join(5_000)
        return process.exitValue()
    } finally {
        try { process.outputStream.close() } catch (_: Exception) {}
        try { process.inputStream.close() } catch (_: Exception) {}
        try { process.errorStream.close() } catch (_: Exception) {}
    }
}

private val MEMORA_COMMANDS = setOf(
    "code-index", "code", "task-context", "scan", "recall", "store", "review", "inbox",
    "mcp", "search", "sessions", "session", "status", "init",
)
