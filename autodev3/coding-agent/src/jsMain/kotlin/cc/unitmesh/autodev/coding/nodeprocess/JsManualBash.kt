@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.nodeprocess

import cc.unitmesh.autodev.agent.startPromise
import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.nodefiles.NodeFiles
import cc.unitmesh.autodev.coding.nodefiles.Workspace
import cc.unitmesh.autodev.coding.nodefiles.awaitNode
import cc.unitmesh.autodev.coding.shell.BashLog
import cc.unitmesh.autodev.coding.shell.BashResult
import cc.unitmesh.autodev.coding.shell.ManualBash
import kotlin.js.Promise
import kotlin.js.json

private inline fun <T> nodeCall(block: () -> T): T = try {
    block()
} catch (failure: dynamic) {
    if (failure is Exception) throw failure
    error(failure?.message as? String ?: js("String")(failure) as String)
}

private class NodeLog(host: dynamic) : BashLog {
    private val file: dynamic = nodeCall { host.openLog() }
    override fun write(text: String) {
        nodeCall { file.write(text) }
    }
    override fun close(keep: Boolean): String? = nodeCall { file.close(keep) as String? }
}

private fun BashResult.toJs(): dynamic {
    val result: dynamic = json(
        "output" to output, "exitCode" to (exitCode ?: undefined),
        "cancelled" to cancelled, "truncated" to truncated,
        "fullOutputPath" to (fullOutputPath ?: undefined)
    )
    if (fullOutputError != null) result.fullOutputError = fullOutputError
    return result
}

@JsExport
class JsManualBash(
    private val host: dynamic,
    private val cwd: String,
    private val onEvent: dynamic,
    private val record: dynamic
) {
    private val runner = ManualBash { NodeLog(host) }
    private val local = if (host.trustedShell == true) {
        val workspace = Workspace(NodeFiles(host), cwd, null, remoteRead = false)
        NodeBash(NodeCall(workspace, json("trustedShell" to true), null))
    } else null

    val isBashRunning get() = runner.isBashRunning
    fun abortBash() = runner.abortBash()

    fun executeBash(command: String, onChunk: dynamic = undefined, options: dynamic = undefined): Promise<dynamic> =
        startPromise {
            val operations = options?.operations
            val id = options?.id ?: undefined
            val stream: (String) -> Unit = { delta ->
                if (onChunk != null) onChunk(delta)
                if (onEvent != null) onEvent(json("type" to "bash_execution_update", "id" to id, "delta" to delta))
            }
            var result: dynamic = undefined
            val journal: suspend (BashResult) -> Unit = {
                result = it.toJs()
                if (record != null) awaitNode(record(command, result, options))
            }
            if (operations == null) {
                runner.executeBash(command, requireNotNull(local) { "Bash operations required" }, stream, journal)
            } else {
                val controller = js("new AbortController()")
                val signal = if (local == null) options.signal else controller.signal
                runner.execute(stream, journal, AbortSignal { signal?.aborted == true }, { controller.abort() }) { _, emit ->
                    nodeCall {
                        val value = awaitNode(host.exec(operations, command, cwd, signal, emit))
                        value.exitCode as Int?
                    }
                }
            }
            result
        }
}
