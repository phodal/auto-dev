package cc.unitmesh.autodev.codemode.jvm

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.codemode.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.io.BufferedReader
import java.io.BufferedWriter
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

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
            .redirectErrorStream(false)
            .start()
        val pid = process.pid()
        val writer = process.outputStream.bufferedWriter()
        val reader = process.inputStream.bufferedReader()
        val writes = Mutex()
        val output = mutableListOf<String>()
        val started = System.nanoTime()
        try {
            val finished = withTimeoutOrNull(request.limits.timeoutMs + 1_000) {
                coroutineScope {
                    val abortWatch = launch {
                        while (!signal.aborted && process.isAlive) {
                            kotlinx.coroutines.delay(20)
                        }
                        if (signal.aborted) {
                            try {
                                writes.withLock { writeLine(writer, buildJsonObject { put("type", "abort") }) }
                            } catch (_: Exception) {
                            }
                            stop(process)
                        }
                    }
                    try {
                        pump(reader, writer, writes, request, host, signal, output)
                    } finally {
                        abortWatch.cancel()
                    }
                }
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            when {
                signal.aborted -> CodeModeResult(false, output, error = CodeModeError("aborted", "Code Mode execution aborted"), pid = pid)
                finished == null || elapsedMs >= request.limits.timeoutMs && !finished.ok ->
                    CodeModeResult(false, output, error = CodeModeError("timeout", "Code Mode execution timed out"), pid = pid)
                else -> finished.copy(pid = pid)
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
        output: MutableList<String>
    ): CodeModeResult = coroutineScope {
        val ready = readLine(reader) ?: error("Code Mode sidecar exited before ready")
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
                return@coroutineScope CodeModeResult(false, output, error = CodeModeError("aborted", "Code Mode execution aborted"))
            }
            val message = readLine(reader) ?: return@coroutineScope CodeModeResult(
                false, output, error = CodeModeError("sandbox", "Code Mode sidecar exited unexpectedly")
            )
            when (message.string("type")) {
                "output" -> output.add(message.string("text").orEmpty())
                "call" -> {
                    val id = message["id"]!!.jsonPrimitive.int
                    val kind = message.string("kind")
                    val name = message.string("name").orEmpty()
                    val args = message["args"] ?: JsonObject(emptyMap())
                    launch {
                        val reply = try {
                            val value = if (kind == "discover") host.discover(name, args) else host.callTool(name, args)
                            buildJsonObject {
                                put("type", "result")
                                put("id", id)
                                put("ok", true)
                                put("value", value)
                            }
                        } catch (failure: Exception) {
                            buildJsonObject {
                                put("type", "result")
                                put("id", id)
                                put("ok", false)
                                put("error", failure.message ?: failure.javaClass.simpleName)
                            }
                        }
                        writes.withLock { writeLine(writer, reply) }
                    }
                }
                "done" -> {
                    val ok = message["ok"] == JsonPrimitive(true)
                    val payload = message.string("payload").orEmpty()
                    return@coroutineScope if (ok) {
                        val value = payload.takeIf { it.isNotEmpty() }?.let { Json.parseToJsonElement(it) }
                        CodeModeResult(true, output.toList(), value)
                    } else {
                        CodeModeResult(false, output.toList(), error = parseError(payload))
                    }
                }
                "crash" -> return@coroutineScope CodeModeResult(
                    false, output.toList(),
                    error = CodeModeError("sandbox", message.string("message") ?: "Code Mode sidecar crashed")
                )
            }
        }
        error("Code Mode sidecar loop ended")
    }

    companion object {
        fun stop(process: Process) {
            if (!process.isAlive) {
                process.waitFor(1, TimeUnit.SECONDS)
                return
            }
            process.destroy()
            if (!process.waitFor(1, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                process.waitFor(2, TimeUnit.SECONDS)
            }
            process.descendants().forEach { child ->
                child.destroyForcibly()
            }
        }

        fun alive(pid: Long) = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
    }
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
    fun resolve(): Path {
        val candidates = listOfNotNull(
            System.getProperty("autodev3.codemode.home"),
            System.getenv("AUTODEV3_CODEMODE_HOME"),
            Path.of("").toAbsolutePath().resolve("codemode/sidecar").toString(),
            Path.of("").toAbsolutePath().resolve("codemode").toString(),
            Path.of("").toAbsolutePath().resolve("autodev3/codemode/sidecar").toString(),
            installHome()?.resolve("codemode")?.toString()
        )
        for (candidate in candidates) {
            val path = Path.of(candidate)
            if (Files.isRegularFile(path.resolve("sidecar.mjs"))) return path
        }
        error("Code Mode sidecar was not found. Set AUTODEV3_CODEMODE_HOME to the sidecar directory.")
    }

    private fun installHome(): Path? {
        val location = SidecarHome::class.java.protectionDomain?.codeSource?.location ?: return null
        val path = Path.of(location.toURI())
        val root = if (Files.isRegularFile(path)) path.parent?.parent else path
        return root
    }
}

private suspend fun readLine(reader: BufferedReader): JsonObject? = withContext(Dispatchers.IO) {
    reader.readLine()?.let { Json.parseToJsonElement(it).jsonObject }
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
        kind = "script",
        message = parsed.string("message") ?: payload,
        stack = parsed.string("stack")
    )
}

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
