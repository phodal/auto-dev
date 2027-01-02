package cc.unitmesh.autodev.host.delegation

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal fun interface CodexRpc {
    suspend fun call(method: String, params: JsonObject): JsonObject
}

/** One dedicated stdio peer. Drain notifications even while the caller is disconnected. */
internal class CodexAppServer(executable: Path, workspace: Path, home: Path) : CodexRpc, AutoCloseable {
    init {
        require(Files.isExecutable(executable) && Files.isDirectory(workspace) && Files.isDirectory(home))
        require(!home.startsWith(workspace))
    }

    private val process = ProcessBuilder(
        executable.toString(), "app-server", "--listen", "stdio://",
        "-c", "memories.generate_memories=false", "-c", "memories.use_memories=false",
    ).directory(workspace.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD)
        .apply { isolateCodex(executable, home) }.start()
    private val output = process.outputStream.bufferedWriter()
    private val requests = ConcurrentHashMap<Int, CompletableDeferred<JsonObject>>()
    private val lock = Mutex()
    private var sequence = 0
    private var initialized = false

    init {
        thread(isDaemon = true, name = "autodev-codex-stdio") {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        val message = Json.parseToJsonElement(line).jsonObject
                        val id = message["id"] as? JsonPrimitive ?: continue
                        if ("method" in message) {
                            // No tool or approval delegation through this connection.
                            write(buildJsonObject {
                                put("id", id)
                                putJsonObject("error") { put("code", -32601); put("message", "Unsupported request") }
                            })
                        } else {
                            id.intOrNull?.let { requests[it]?.complete(message) }
                        }
                    }
                }
            } catch (_: Exception) {
                process.destroy()
            } finally {
                requests.values.forEach { it.completeExceptionally(IOException("Codex 连接已断开")) }
            }
        }
    }

    @Synchronized
    private fun write(message: JsonObject) {
        output.write(message.toString())
        output.newLine()
        output.flush()
    }

    override suspend fun call(method: String, params: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!initialized) {
                exchange("initialize", buildJsonObject {
                    putJsonObject("clientInfo") { put("name", "autodev"); put("version", "4") }
                    putJsonObject("capabilities") { put("experimentalApi", true) }
                })
                write(buildJsonObject { put("method", "initialized") })
                initialized = true
            }
            exchange(method, params)
        }
    }

    private suspend fun exchange(method: String, params: JsonObject): JsonObject {
        val id = ++sequence
        val reply = CompletableDeferred<JsonObject>()
        requests[id] = reply
        try {
            write(buildJsonObject { put("id", id); put("method", method); put("params", params) })
            val message = withTimeout(25_000) { reply.await() }
            return message["result"] as? JsonObject ?: throw IOException("Codex 拒绝了 $method")
        } finally {
            requests.remove(id)
        }
    }

    override fun close() {
        try { output.close() } catch (_: IOException) { process.destroy() }
        if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
    }
}
