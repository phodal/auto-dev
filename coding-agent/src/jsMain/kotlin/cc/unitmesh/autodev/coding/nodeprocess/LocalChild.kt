package cc.unitmesh.autodev.coding.nodeprocess

import cc.unitmesh.autodev.coding.tools.OperationContext
import kotlin.js.json
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

// Pi waitForChildProcess re-arms this grace on every post-exit chunk.
private const val EXIT_STDIO_GRACE_MS = 100L

private class Chunk(val stream: dynamic, val text: String, val stderr: Boolean)

private fun mappedExit(host: dynamic, code: Int?, signal: dynamic): Int? {
    if (code != null) return code
    val name = signal as? String ?: return null
    val table = host.signals ?: return null
    val number = table[name] as? Int ?: return null
    return 128 + number
}

private fun dropStdio(child: dynamic) {
    try { child.stdin?.destroy() } catch (_: dynamic) {}
    try { child.stdout?.destroy() } catch (_: dynamic) {}
    try { child.stderr?.destroy() } catch (_: dynamic) {}
}

// Pause each pipe until its previous chunk has been consumed, even across a suspended JS update.
internal suspend fun NodeCall.runChild(
    context: OperationContext, executable: String, args: Array<String>, cwd: String, env: dynamic,
    stdin: String? = null,
    idleAfterExit: Boolean = false,
    consume: suspend (String, Boolean) -> Boolean
): Int? = runLocalChild(host, context, executable, args, cwd, env, stdin, idleAfterExit, consume)

internal suspend fun runLocalChild(
    host: dynamic, context: OperationContext, executable: String, args: Array<String>, cwd: String, env: dynamic,
    stdin: String? = null,
    idleAfterExit: Boolean = false,
    consume: suspend (String, Boolean) -> Boolean
): Int? = coroutineScope {
    val group = host.process.platform != "win32"
    val settings = json(
        "cwd" to cwd, "env" to env,
        "stdio" to arrayOf(if (stdin != null) "pipe" else "ignore", "pipe", "pipe"),
        "detached" to group, "windowsHide" to true
    )
    val chunks = Channel<Chunk>(2)
    val closed = CompletableDeferred<Int?>()
    context.checkActive()
    val child = host.spawn(executable, args, settings)
    var completed = false
    var settled = false
    var exited = false
    var exitStatus: Int? = null
    var stdoutEnded = child.stdout == null
    var stderrEnded = child.stderr == null
    var held = 0
    var idleJob: Job? = null
    val owner = this

    fun release(code: Int?) {
        idleJob?.cancel()
        idleJob = null
        if (!closed.isCompleted) closed.complete(code)
        if (settled) return
        settled = true
        chunks.close()
        // Idle release happens with empty queues; close may still have paused chunks to drain.
        if (held == 0) dropStdio(child)
    }

    fun armIdle() {
        if (!idleAfterExit || !exited || settled || held > 0) return
        idleJob?.cancel()
        idleJob = owner.launch {
            delay(EXIT_STDIO_GRACE_MS)
            if (!settled && held == 0) release(exitStatus)
        }
    }

    val failed: (dynamic) -> Unit = { cause ->
        idleJob?.cancel()
        idleJob = null
        chunks.close(IllegalStateException("$executable: " + cause.message))
    }
    child.once("error", failed)
    if (idleAfterExit) {
        child.once("exit", { code: Int?, signal: dynamic ->
            exited = true
            exitStatus = mappedExit(host, code, signal ?: child.signalCode)
            if (stdoutEnded && stderrEnded) release(exitStatus) else armIdle()
            Unit
        })
    }
    child.once("close", { code: Int?, signal: dynamic ->
        release(mappedExit(host, code, signal ?: child.signalCode))
        Unit
    })
    fun read(stream: dynamic, stderr: Boolean) {
        stream.on("error", failed)
        stream.setEncoding("utf8")
        if (idleAfterExit) {
            stream.once("end", {
                if (stderr) stderrEnded = true else stdoutEnded = true
                if (exited && stdoutEnded && stderrEnded) release(exitStatus)
                Unit
            })
        }
        stream.on("data", { text: String ->
            if (settled) return@on
            stream.pause()
            held++
            idleJob?.cancel()
            idleJob = null
            val sent = chunks.trySend(Chunk(stream, text, stderr))
            if (sent.isFailure) {
                held--
                stream.resume()
                if (!sent.isClosed) {
                    chunks.close(IllegalStateException("Process output queue exceeded"))
                }
            }
            Unit
        })
    }
    try {
        if (stdin != null) {
            child.stdin?.on("error", failed)
            child.stdin?.end(stdin)
        }
        read(child.stdout, false)
        read(child.stderr, true)
        for (chunk in chunks) {
            context.checkActive()
            if (!consume(chunk.text, chunk.stderr)) return@coroutineScope null
            chunk.stream.resume()
            held--
            armIdle()
        }
        dropStdio(child)
        val code = closed.await()
        context.checkActive()
        // close may never fire if a descendant still holds the original pipe write ends.
        try { child.unref() } catch (_: dynamic) {}
        // Keep this assignment adjacent to return, with no intervening suspension.
        completed = true
        return@coroutineScope code
    } finally {
        idleJob?.cancel()
        if (!completed) {
            // Child close does not complete an operation while its output consumer is suspended.
            // On cancellation or consumer failure, descendants must still be terminated.
            val pid = child.pid as? Int
            try {
                if (group && pid != null) host.process.kill(-pid, "SIGKILL")
                else if (pid != null) child.kill("SIGKILL")
            } catch (_: dynamic) {
                try { child.kill("SIGKILL") } catch (_: dynamic) {}
            }
            dropStdio(child)
            withContext(NonCancellable) { closed.await() }
        }
    }
}
