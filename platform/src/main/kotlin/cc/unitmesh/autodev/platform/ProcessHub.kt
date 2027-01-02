package cc.unitmesh.autodev.platform

import kotlinx.serialization.json.JsonObject
import java.io.BufferedWriter
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

data class LiveProcess(
    val id: String,
    val agentId: String,
    val command: String,
    val process: Process,
    val output: StringBuilder = StringBuilder(),
    val stdin: BufferedWriter? = process.outputStream.bufferedWriter(),
    @Volatile var state: String = "running",
    @Volatile var exitCode: Int? = null,
)

/** Tracks background commands started by platform agents. */
class ProcessHub {
    private val processes = ConcurrentHashMap<String, LiveProcess>()
    private val exitListeners = ConcurrentHashMap<String, MutableList<(LiveProcess) -> Unit>>()

    fun start(agentId: String, command: String, workspace: Path): LiveProcess {
        val builder = ProcessBuilder("/bin/bash", "--noprofile", "--norc", "-c", command)
            .directory(workspace.toFile())
            .redirectErrorStream(true)
        // Match the host shell allowlist so platform commands do not inherit secrets.
        builder.environment().keys.retainAll(PROCESS_ENVIRONMENT_ALLOWLIST)
        val process = builder.start()
        val live = LiveProcess(newId("prc"), agentId, command, process)
        processes[live.id] = live
        val reader = thread(name = "autodev-proc-out-${live.id}", isDaemon = true) {
            drainOutput(live)
        }
        thread(name = "autodev-proc-${live.id}", isDaemon = true) {
            try {
                val code = process.waitFor()
                // Give the reader a bounded chance to finish the pipe. A descendant that
                // keeps stdout open must not block the terminal state.
                reader.join(OUTPUT_DRAIN_JOIN_MILLIS)
                synchronized(live) {
                    live.exitCode = code
                    if (live.state != "killed") live.state = if (code == 0) "exited" else "failed"
                }
            } catch (_: Exception) {
                reader.join(OUTPUT_DRAIN_JOIN_MILLIS)
                synchronized(live) {
                    if (live.state == "running") live.state = "failed"
                }
            } finally {
                notifyExit(live)
            }
        }
        return live
    }

    fun onExit(live: LiveProcess, listener: (LiveProcess) -> Unit) {
        val invokeNow = synchronized(live) {
            if (live.state != "running") {
                true
            } else {
                exitListeners.computeIfAbsent(live.id) { mutableListOf() }.add(listener)
                false
            }
        }
        if (invokeNow) listener(live)
    }

    fun get(processId: String) = processes[processId] ?: throw PlatformException(404, "Process not found")

    fun snapshot(live: LiveProcess, offset: Int = 0): JsonObject {
        val text = synchronized(live.output) { live.output.toString() }
        val slice = if (offset in 0..text.length) text.substring(offset) else text
        return jsonOf(
            "process_id" to live.id,
            "agent_id" to live.agentId,
            "state" to live.state,
            "exit_code" to live.exitCode,
            "output" to slice.take(16_384),
            "next_offset" to (offset + slice.take(16_384).length),
        )
    }

    fun write(processId: String, data: String) {
        val live = get(processId)
        if (live.state != "running") throw PlatformException(409, "Process is not running")
        live.stdin?.apply { write(data); flush() }
    }

    fun stop(processId: String, terminate: Boolean) {
        val live = get(processId)
        destroyProcessTree(live.process, terminate)
        synchronized(live) { live.state = "killed" }
    }

    private fun drainOutput(live: LiveProcess) {
        try {
            live.process.inputStream.bufferedReader().use { reader ->
                val buffer = CharArray(1024)
                while (true) {
                    val read = reader.read(buffer)
                    if (read < 0) break
                    synchronized(live.output) {
                        live.output.append(buffer, 0, read)
                        if (live.output.length > MAX_PROCESS_OUTPUT) {
                            live.output.delete(0, live.output.length - MAX_PROCESS_OUTPUT)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // A descendant may keep the pipe open after the shell exits, and stop() may close it.
        }
    }

    private fun destroyProcessTree(process: Process, forcible: Boolean) {
        val descendants = process.toHandle().descendants().toList()
        descendants.forEach { handle ->
            if (forcible) handle.destroyForcibly() else handle.destroy()
        }
        if (forcible) process.destroyForcibly() else process.destroy()
    }

    fun list(agentId: String) = processes.values.filter { it.agentId == agentId }.map { snapshot(it) }

    fun watch(processId: String, pattern: String): JsonObject {
        val live = get(processId)
        val text = synchronized(live.output) { live.output.toString() }
        val matches = text.lineSequence().filter { Regex(pattern).containsMatchIn(it) }.take(20).toList()
        return jsonOf("process_id" to processId, "matches" to matches, "state" to live.state)
    }

    private fun notifyExit(live: LiveProcess) {
        val listeners = synchronized(live) { exitListeners.remove(live.id).orEmpty() }
        listeners.forEach { listener ->
            runCatching { listener(live) }
        }
    }
}

private const val MAX_PROCESS_OUTPUT = 1_048_576
private const val OUTPUT_DRAIN_JOIN_MILLIS = 300L
internal val PROCESS_ENVIRONMENT_ALLOWLIST = setOf("PATH", "LANG", "LC_ALL", "LC_CTYPE", "TMPDIR", "TZ")
