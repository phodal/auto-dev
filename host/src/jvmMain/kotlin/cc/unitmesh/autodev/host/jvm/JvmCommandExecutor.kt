package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.coding.shell.CommandExecutor
import cc.unitmesh.autodev.coding.shell.ExecBudget
import cc.unitmesh.autodev.coding.shell.ExecOptions
import cc.unitmesh.autodev.coding.shell.ExecResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction.REPLACE
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private const val FORCE_KILL_DELAY_MS = 5_000L
private const val READ_CHUNK = 8192

/** Argv runner confined to one workspace. Commands are not passed through a shell. */
class JvmCommandExecutor internal constructor(root: Path, private val inheritEnvironment: Boolean) : CommandExecutor {
    constructor(root: Path) : this(root, true)

    private val workspace = JvmWorkspace(root)

    override suspend fun execute(
        command: String,
        args: List<String>,
        cwd: String,
        options: ExecOptions
    ): ExecResult = withContext(Dispatchers.IO) {
        require(options.maxBuffer >= 0) { "maxBuffer must be a nonnegative integer" }
        val budget = ExecBudget(options.maxBuffer)
        val directory = workingDirectory(cwd)
        val argv = ArrayList<String>(args.size + 1)
        argv.add(resolveCommand(command, directory))
        argv.addAll(args)

        val process = try {
            ProcessBuilder(argv).directory(directory.toFile()).apply {
                if (!inheritEnvironment) retainProcessEnvironment()
            }.start()
        } catch (error: IOException) {
            return@withContext ExecResult("", error.message.orEmpty(), 1, killed = false, truncated = false)
        } catch (error: SecurityException) {
            return@withContext ExecResult("", error.message.orEmpty(), 1, killed = false, truncated = false)
        }

        val stdout = Utf8Collector()
        val stderr = Utf8Collector()
        val outBuf = ByteArray(READ_CHUNK)
        val errBuf = ByteArray(READ_CHUNK)
        val descendants = LinkedHashSet<ProcessHandle>()
        var killed = false
        var forceKillAt = Long.MAX_VALUE
        var drainedAfterExit = false
        val startedAt = System.nanoTime()
        val timeoutMs = options.timeout?.takeIf { it > 0L }

        fun snapshot() {
            try {
                process.descendants().use { stream -> stream.forEach(descendants::add) }
            } catch (_: RuntimeException) {
            }
        }

        fun requestKill() {
            if (killed) return
            killed = true
            process.destroy()
            forceKillAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FORCE_KILL_DELAY_MS)
        }

        try {
            process.outputStream.close()
            snapshot()
            if (options.signal.aborted) requestKill()
            while (true) {
                currentCoroutineContext().ensureActive()
                snapshot()
                if (options.signal.aborted) requestKill()
                if (timeoutMs != null && elapsedMs(startedAt) >= timeoutMs) requestKill()
                if (killed && process.isAlive && System.nanoTime() >= forceKillAt) process.stopTree()

                val outCount = readAvailable(process.inputStream, outBuf)
                val errCount = readAvailable(process.errorStream, errBuf)
                if (outCount > 0) accept(budget, stdout, outBuf, outCount)
                if (errCount > 0) accept(budget, stderr, errBuf, errCount)
                if (budget.truncated) {
                    closeQuietly(process.inputStream)
                    closeQuietly(process.errorStream)
                    requestKill()
                }

                val exited = !process.isAlive
                if (exited && outCount <= 0 && errCount <= 0) {
                    // One extra poll catches late pipe bytes without waiting on a descendant that holds stdout.
                    if (!drainedAfterExit) {
                        drainedAfterExit = true
                        delay(20)
                        continue
                    }
                    break
                }
                if (!exited) drainedAfterExit = false
                if (outCount <= 0 && errCount <= 0) delay(10)
            }

            if (budget.truncated) {
                stdout.discardIncomplete()
                stderr.discardIncomplete()
            } else {
                stdout.finish()
                stderr.finish()
            }

            val exit = waitCode(process)
            val code = if (budget.truncated && exit == 0) 1 else exit
            ExecResult(stdout.text(), stderr.text(), code, killed, budget.truncated)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            try {
                snapshot()
                if (process.isAlive) process.stopTree()
                descendants.forEach { handle ->
                    if (handle.isAlive) handle.destroyForcibly()
                }
            } finally {
                closeQuietly(process.inputStream)
                closeQuietly(process.errorStream)
                closeQuietly(process.outputStream)
            }
        }
    }

    private fun workingDirectory(cwd: String): Path {
        val target = workspace.resolve(cwd.ifBlank { "." })
        require(Files.isDirectory(target, NOFOLLOW_LINKS)) { "Expected a working directory" }
        return target
    }

    private fun resolveCommand(command: String, cwd: Path): String {
        if (command.isEmpty()) return command
        val path = Path.of(command)
        val bare = !command.contains('/') && !command.contains('\\')
        if (path.isAbsolute || (bare && path.none { it.toString() == ".." })) return command
        require(path.none { it.toString() == ".." }) { "Parent traversal is not allowed" }
        val resolved = cwd.resolve(path).normalize()
        require(resolved.startsWith(workspace.real)) { "Path outside workspace" }
        return resolved.toString()
    }
}

private fun accept(budget: ExecBudget, sink: Utf8Collector, buf: ByteArray, count: Int) {
    val keep = budget.take(count)
    if (keep > 0) sink.write(buf, keep)
}

private fun readAvailable(stream: InputStream, buf: ByteArray): Int = try {
    val pending = stream.available()
    if (pending <= 0) 0 else stream.read(buf, 0, minOf(pending, buf.size)).coerceAtLeast(0)
} catch (_: IOException) {
    0
}

private fun waitCode(process: Process): Int {
    if (process.isAlive) process.waitFor(1, TimeUnit.SECONDS)
    return try {
        process.exitValue()
    } catch (_: IllegalThreadStateException) {
        1
    }
}

private fun elapsedMs(startedAt: Long): Long =
    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

private fun closeQuietly(stream: java.io.Closeable) {
    try {
        stream.close()
    } catch (_: IOException) {
    }
}

/** Incremental UTF-8 decode that can drop a trailing incomplete sequence. */
private class Utf8Collector {
    private val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(REPLACE).onUnmappableCharacter(REPLACE)
    private val bytes = ByteBuffer.allocate(READ_CHUNK + 4)
    private val chars = CharBuffer.allocate(READ_CHUNK + 4)
    private val text = StringBuilder()

    fun write(source: ByteArray, length: Int) {
        var offset = 0
        while (offset < length) {
            if (bytes.remaining() == 0) decode(end = false)
            check(bytes.remaining() > 0) { "UTF-8 decoder made no progress" }
            val count = minOf(length - offset, bytes.remaining())
            bytes.put(source, offset, count)
            offset += count
            decode(end = false)
        }
    }

    fun finish() {
        decode(end = true)
        chars.clear()
        decoder.flush(chars)
        if (chars.position() > 0) text.append(chars.flip())
        reset()
    }

    fun discardIncomplete() {
        decode(end = false)
        reset()
    }

    fun text(): String = text.toString()

    private fun decode(end: Boolean) {
        decoder.decode(bytes.flip(), chars, end)
        bytes.compact()
        if (chars.position() > 0) text.append(chars.flip())
        chars.clear()
    }

    private fun reset() {
        bytes.clear()
        chars.clear()
        decoder.reset()
    }
}
