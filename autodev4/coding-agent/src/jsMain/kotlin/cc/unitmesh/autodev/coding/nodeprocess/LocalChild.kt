package cc.unitmesh.autodev.coding.nodeprocess

import cc.unitmesh.autodev.coding.tools.OperationContext
import kotlin.js.json
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

private class Chunk(val stream: dynamic, val text: String, val stderr: Boolean)

// Pause each pipe until its previous chunk has been consumed, even across a suspended JS update.
internal suspend fun NodeCall.runChild(
    context: OperationContext, executable: String, args: Array<String>, cwd: String, env: dynamic,
    consume: suspend (String, Boolean) -> Boolean
): Int? {
    val group = host.process.platform != "win32"
    val settings = json(
        "cwd" to cwd, "env" to env, "stdio" to arrayOf("ignore", "pipe", "pipe"),
        "detached" to group, "windowsHide" to true
    )
    val chunks = Channel<Chunk>(2)
    val closed = CompletableDeferred<Int?>()
    context.checkActive()
    val child = host.spawn(executable, args, settings)
    val failed: (dynamic) -> Unit = { cause ->
        chunks.close(IllegalStateException("$executable: " + cause.message))
    }
    child.once("error", failed)
    child.once("close", { code: Int?, _: dynamic ->
        closed.complete(code)
        chunks.close()
        Unit
    })
    fun read(stream: dynamic, stderr: Boolean) {
        stream.on("error", failed)
        stream.setEncoding("utf8")
        stream.on("data", { text: String ->
            stream.pause()
            if (chunks.trySend(Chunk(stream, text, stderr)).isFailure) {
                chunks.close(IllegalStateException("Process output queue exceeded"))
            }
            Unit
        })
    }
    try {
        read(child.stdout, false)
        read(child.stderr, true)
        for (chunk in chunks) {
            context.checkActive()
            if (!consume(chunk.text, chunk.stderr)) return null
            chunk.stream.resume()
        }
        return closed.await()
    } finally {
        if (!closed.isCompleted) {
            // A shell may already have exited while descendants still own its pipes.
            val pid = child.pid as? Int
            try {
                if (group && pid != null) host.process.kill(-pid, "SIGKILL")
                else if (pid != null) child.kill("SIGKILL")
            } catch (_: dynamic) {
                child.kill("SIGKILL")
            }
            child.stdout?.destroy()
            child.stderr?.destroy()
            withContext(NonCancellable) { closed.await() }
        }
    }
}
