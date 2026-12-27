package cc.unitmesh.autodev.codemode.jvm

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.codemode.*
import cc.unitmesh.autodev.coding.tools.DEFAULT_MAX_BYTES
import cc.unitmesh.autodev.coding.tools.DEFAULT_MAX_LINES
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.BufferedReader
import java.io.BufferedWriter
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * JavaScript engine that runs guest code in QuickJS compiled to WASM.
 *
 * Each execution starts a Node sidecar process. The guest VM has no filesystem
 * or network capability; tool and discovery requests are relayed to the host.
 */
class QuickJsCodeModeEngine(
    private val sidecarHome: Path = SidecarHome.resolve(),
    private val nodeBinary: String = System.getenv("AUTODEV3_NODE") ?: "node"
) : CodeModeEngine {
    override val language = GuestLanguage.JAVASCRIPT

    override suspend fun execute(
        request: CodeModeRequest,
        host: CodeModeGuestHost,
        signal: AbortSignal
    ): CodeModeResult = withContext(Dispatchers.IO) {
        require(request.language == GuestLanguage.JAVASCRIPT) {
            "QuickJS engine only executes JavaScript"
        }
        val script = sidecarHome.resolve("sidecar.mjs")
        check(Files.isRegularFile(script)) { "Code Mode sidecar is missing: $script" }
        val process = ProcessBuilder(nodeBinary, script.toString())
            .directory(sidecarHome.toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        val pid = process.pid()
        val writer = process.outputStream.bufferedWriter()
        val reader = process.inputStream.bufferedReader()
        val writes = Mutex()
        val output = BoundedOutput()
        val timedOut = AtomicBoolean(false)
        val completed = AtomicBoolean(false)
        try {
            coroutineScope {
                val abortWatch = launch {
                    while (!signal.aborted && process.isAlive) delay(20)
                    if (signal.aborted) stop(process)
                }
                val cancelWatch = launch {
                    try {
                        awaitCancellation()
                    } finally {
                        stop(process)
                    }
                }
                val deadlineWatch = launch {
                    delay(request.limits.timeoutMs)
                    if (process.isAlive) {
                        timedOut.set(true)
                        stop(process)
                    }
                }
                try {
                    val finished = try {
                        pump(reader, writer, writes, request, host, signal, output, timedOut, completed)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        classifiedStop(signal, timedOut, output, pid) ?: throw failure
                    }
                    when {
                        signal.aborted && !completed.get() -> CodeModeResult(
                            false, output.snapshot(),
                            error = CodeModeError("aborted", "Code Mode execution aborted"),
                            pid = pid,
                            truncated = output.truncated || finished.truncated,
                            truncatedBy = output.truncatedBy ?: finished.truncatedBy
                        )
                        timedOut.get() && !completed.get() -> CodeModeResult(
                            false, output.snapshot(),
                            error = CodeModeError("timeout", "Code Mode execution timed out"),
                            pid = pid,
                            truncated = output.truncated || finished.truncated,
                            truncatedBy = output.truncatedBy ?: finished.truncatedBy
                        )
                        else -> finished.copy(
                            output = output.snapshot(),
                            pid = pid,
                            truncated = output.truncated || finished.truncated,
                            truncatedBy = output.truncatedBy ?: finished.truncatedBy
                        )
                    }
                } finally {
                    abortWatch.cancel()
                    deadlineWatch.cancel()
                    cancelWatch.cancel()
                }
            }
        } finally {
            stop(process)
        }
    }

    private suspend fun pump(
        reader: BufferedReader,
        writer: BufferedWriter,
        writes: Mutex,
        request: CodeModeRequest,
        host: CodeModeGuestHost,
        signal: AbortSignal,
        output: BoundedOutput,
        timedOut: AtomicBoolean,
        completed: AtomicBoolean
    ): CodeModeResult = coroutineScope {
        val calls = mutableListOf<Job>()
        try {
            val ready = try {
                readLine(reader)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                classifiedStop(signal, timedOut, output)?.let { return@coroutineScope it }
                if (failure.message.orEmpty().contains("oversized IPC line")) {
                    return@coroutineScope CodeModeResult(
                        false, output.snapshot(),
                        error = CodeModeError("sandbox", failure.message ?: "Code Mode sidecar sent an oversized IPC line"),
                        truncated = output.truncated,
                        truncatedBy = output.truncatedBy
                    )
                }
                throw failure
            }
            if (ready == null) {
                classifiedStop(signal, timedOut, output)?.let { return@coroutineScope it }
                error("Code Mode sidecar exited before ready")
            }
            check(ready.string("type") == "ready") { "Code Mode sidecar did not become ready" }
            writes.withLock {
                writeLine(writer, buildJsonObject {
                    put("type", "start")
                    put("code", request.source)
                    put("timeoutMs", request.limits.timeoutMs)
                    put("memoryLimitBytes", request.limits.memoryLimitBytes)
                    putJsonArray("tools") {
                        for (tool in request.tools) addJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                        }
                    }
                })
            }
            while (true) {
                if (signal.aborted) {
                    return@coroutineScope CodeModeResult(
                        false, output.snapshot(),
                        error = CodeModeError("aborted", "Code Mode execution aborted"),
                        truncated = output.truncated,
                        truncatedBy = output.truncatedBy
                    )
                }
                val message = try {
                    readLine(reader)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    classifiedStop(signal, timedOut, output)?.let { return@coroutineScope it }
                    if (failure.message.orEmpty().contains("oversized IPC line")) {
                        return@coroutineScope CodeModeResult(
                            false, output.snapshot(),
                            error = CodeModeError("sandbox", failure.message ?: "Code Mode sidecar sent an oversized IPC line"),
                            truncated = output.truncated,
                            truncatedBy = output.truncatedBy
                        )
                    }
                    throw failure
                } ?: return@coroutineScope (
                    classifiedStop(signal, timedOut, output)
                        ?: CodeModeResult(
                            false, output.snapshot(),
                            error = CodeModeError("sandbox", "Code Mode sidecar exited unexpectedly"),
                            truncated = output.truncated,
                            truncatedBy = output.truncatedBy
                        )
                    )
                when (message.string("type")) {
                    "output" -> output.add(message.string("text").orEmpty())
                    "truncated" -> output.markTruncated(message.string("by"))
                    "call" -> {
                        val id = message["id"]!!.jsonPrimitive.int
                        val kind = message.string("kind")
                        val name = message.string("name").orEmpty()
                        val args = message["args"] ?: JsonObject(emptyMap())
                        calls += launch {
                            val reply = try {
                                val value = if (kind == "discover") host.discover(name, args) else host.callTool(name, args)
                                buildJsonObject {
                                    put("type", "result")
                                    put("id", id)
                                    put("ok", true)
                                    put("value", value)
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                buildJsonObject {
                                    put("type", "result")
                                    put("id", id)
                                    put("ok", false)
                                    put("error", failure.message ?: failure.javaClass.simpleName)
                                }
                            }
                            try {
                                writes.withLock { writeLine(writer, reply) }
                            } catch (_: Exception) {
                            }
                        }
                    }
                    "done" -> {
                        val ok = message["ok"] == JsonPrimitive(true)
                        val payload = message.string("payload").orEmpty()
                        val truncated = output.truncated || message["truncated"] == JsonPrimitive(true)
                        val truncatedBy = output.truncatedBy ?: message.string("truncatedBy")
                        completed.set(true)
                        return@coroutineScope if (ok) {
                            val value = payload.takeIf { it.isNotEmpty() }?.let { text ->
                                runCatching { Json.parseToJsonElement(text) }.getOrElse { JsonPrimitive(text) }
                            }
                            CodeModeResult(true, output.snapshot(), value, truncated = truncated, truncatedBy = truncatedBy)
                        } else {
                            CodeModeResult(false, output.snapshot(), error = parseError(payload), truncated = truncated, truncatedBy = truncatedBy)
                        }
                    }
                    "crash" -> return@coroutineScope CodeModeResult(
                        false, output.snapshot(),
                        error = CodeModeError("sandbox", message.string("message") ?: "Code Mode sidecar crashed"),
                        truncated = output.truncated,
                        truncatedBy = output.truncatedBy
                    )
                }
            }
            error("Code Mode sidecar loop ended")
        } finally {
            calls.forEach { it.cancel() }
        }
    }

    companion object {
        const val MAX_IPC_LINE_CHARS = 256 * 1024

        fun stop(process: Process) {
            val children = process.descendants().toList()
            if (process.isAlive) {
                process.destroy()
                if (!process.waitFor(1, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    process.waitFor(2, TimeUnit.SECONDS)
                }
            } else {
                process.waitFor(1, TimeUnit.SECONDS)
            }
            for (child in children) {
                child.destroyForcibly()
            }
        }

        fun alive(pid: Long) = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
    }
}

internal class BoundedOutput(
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val maxBytes: Int = DEFAULT_MAX_BYTES
) {
    private val items = mutableListOf<String>()
    private var bytes = 0
    private var lines = 0
    var truncated: Boolean = false
        private set
    var truncatedBy: String? = null
        private set

    fun add(text: String) {
        if (truncated) return
        val remainingLines = maxLines - lines
        if (remainingLines <= 0) {
            markTruncated("lines")
            return
        }
        var candidate = text
        if (streamedLineCount(candidate) > remainingLines) {
            candidate = takeLinePrefix(candidate, remainingLines)
            markTruncated("lines")
        }
        val remaining = maxBytes - bytes
        if (remaining <= 0) {
            markTruncated("bytes")
            return
        }
        val size = candidate.encodeToByteArray().size
        if (size <= remaining) {
            if (candidate.isNotEmpty() || text.isEmpty()) {
                items.add(candidate)
                bytes += size + 1
                lines += streamedLineCount(candidate)
            }
            return
        }
        val prefix = utf8Prefix(candidate, remaining)
        if (prefix.isNotEmpty()) {
            items.add(prefix)
            bytes += prefix.encodeToByteArray().size
            lines += streamedLineCount(prefix)
        }
        markTruncated("bytes")
    }

    fun markTruncated(by: String? = null) {
        truncated = true
        if (truncatedBy == null) truncatedBy = by
    }

    fun snapshot(): List<String> = items.toList()
}

internal fun streamedLineCount(text: String): Int {
    // Empty messages still occupy one joined output line. A trailing newline
    // also consumes a line so later messages cannot exceed the budget.
    if (text.isEmpty()) return 1
    return text.count { it == '\n' } + 1
}

internal fun takeLinePrefix(text: String, maxLines: Int): String {
    if (maxLines <= 0) return ""
    var seen = 0
    for (index in text.indices) {
        if (text[index] != '\n') continue
        seen += 1
        if (seen >= maxLines) return text.substring(0, index)
    }
    return text
}

internal fun utf8Prefix(text: String, maxBytes: Int): String {
    if (maxBytes <= 0) return ""
    var used = 0
    var end = 0
    var index = 0
    while (index < text.length) {
        val width = if (text[index].isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()) 2 else 1
        val next = text.substring(index, index + width)
        val size = next.encodeToByteArray().size
        if (used + size > maxBytes) break
        used += size
        index += width
        end = index
    }
    return text.substring(0, end)
}

class JvmCodeModeEngines(
    private val javascript: CodeModeEngine = QuickJsCodeModeEngine()
) : CodeModeEngines {
    override fun engine(language: GuestLanguage): CodeModeEngine = when (language) {
        GuestLanguage.JAVASCRIPT -> javascript
        GuestLanguage.PYTHON -> throw UnsupportedOperationException(
            "Python Code Mode is not implemented. The engine interface is language-neutral so a later sidecar can plug in."
        )
    }
}

object SidecarHome {
    fun resolve(): Path = resolve(
        property = System.getProperty("autodev3.codemode.home"),
        environment = System.getenv("AUTODEV3_CODEMODE_HOME"),
        install = installHome()?.resolve("codemode")
    )

    internal fun resolve(property: String?, environment: String?, install: Path?): Path {
        val explicit = listOfNotNull(property, environment).map { it.trim() }.filter { it.isNotEmpty() }
        if (explicit.isNotEmpty()) {
            for (candidate in explicit) {
                val path = Path.of(candidate).toAbsolutePath().normalize()
                if (Files.isRegularFile(path.resolve("sidecar.mjs"))) return path
            }
            error("Code Mode sidecar was not found. Set AUTODEV3_CODEMODE_HOME to the sidecar directory.")
        }
        val installed = install?.toAbsolutePath()?.normalize()
        if (installed != null && Files.isRegularFile(installed.resolve("sidecar.mjs"))) return installed
        error("Code Mode sidecar was not found. Set AUTODEV3_CODEMODE_HOME to the sidecar directory.")
    }

    private fun installHome(): Path? {
        val location = SidecarHome::class.java.protectionDomain?.codeSource?.location ?: return null
        val path = Path.of(location.toURI()).toAbsolutePath().normalize()
        val root = if (Files.isRegularFile(path)) path.parent?.parent else path
        return root
    }
}

private fun classifiedStop(
    signal: AbortSignal,
    timedOut: AtomicBoolean,
    output: BoundedOutput,
    pid: Long? = null
): CodeModeResult? = when {
    signal.aborted -> CodeModeResult(
        false, output.snapshot(),
        error = CodeModeError("aborted", "Code Mode execution aborted"),
        pid = pid,
        truncated = output.truncated,
        truncatedBy = output.truncatedBy
    )
    timedOut.get() -> CodeModeResult(
        false, output.snapshot(),
        error = CodeModeError("timeout", "Code Mode execution timed out"),
        pid = pid,
        truncated = output.truncated,
        truncatedBy = output.truncatedBy
    )
    else -> null
}

private suspend fun readLine(reader: BufferedReader): JsonObject? = runInterruptible(Dispatchers.IO) {
    val line = StringBuilder()
    while (true) {
        val next = reader.read()
        if (next < 0) {
            if (line.isEmpty()) return@runInterruptible null
            break
        }
        if (next == '\n'.code) break
        if (next == '\r'.code) continue
        if (line.length >= QuickJsCodeModeEngine.MAX_IPC_LINE_CHARS) {
            error("Code Mode sidecar sent an oversized IPC line")
        }
        line.append(next.toChar())
    }
    Json.parseToJsonElement(line.toString()).jsonObject
}

private fun writeLine(writer: BufferedWriter, message: JsonObject) {
    writer.write(message.toString())
    writer.newLine()
    writer.flush()
}

private fun parseError(payload: String): CodeModeError {
    val parsed = runCatching { Json.parseToJsonElement(payload).jsonObject }.getOrNull()
    return if (parsed == null) CodeModeError("script", payload.ifBlank { "Script failed" })
    else CodeModeError(
        kind = parsed.string("kind")?.takeIf { it.isNotBlank() } ?: "script",
        message = parsed.string("message") ?: payload,
        stack = parsed.string("stack")
    )
}

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
