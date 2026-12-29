@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.startPromise
import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.shell.CommandExecutor
import cc.unitmesh.autodev.coding.shell.ExecBudget
import cc.unitmesh.autodev.coding.shell.ExecOptions
import cc.unitmesh.autodev.coding.shell.ExecResult
import kotlin.js.Promise
import kotlin.js.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val DEFAULT_EXEC_MAX_BUFFER = 268435456
private const val FORCE_KILL_DELAY_MS = 5000
private const val EXIT_STDIO_GRACE_MS = 100
private const val ABORT_POLL_MS = 15L

/** Node host CommandExecutor. Host must supply spawn, StringDecoder, buffer limits and signals. */
class NodeCommandExecutor(private val host: dynamic) : CommandExecutor {
    override suspend fun execute(
        command: String, args: List<String>, cwd: String, options: ExecOptions
    ): ExecResult = runNodeExec(
        host, command, args.toTypedArray(), cwd,
        timeoutMs = options.timeout?.toDouble(),
        maxBuffer = options.maxBuffer,
        nativeSignal = null,
        kmpSignal = options.signal,
        clampDefault = true,
    )
}

@JsExport
fun jsExecCommand(
    host: dynamic, command: String, args: dynamic, cwd: String, options: dynamic = undefined
): Promise<dynamic> = startPromise {
    val limit = maxStringLength(host)
    val raw = options?.maxBuffer
    val maxBuffer = if (missing(raw)) minOf(DEFAULT_EXEC_MAX_BUFFER, limit) else readMaxBuffer(raw, limit)
    val timeout = options?.timeout
    val timeoutMs = if (timeout is Number) timeout.toDouble() else null
    runNodeExec(
        host, command, args, cwd, timeoutMs, maxBuffer,
        nativeSignal = options?.signal, kmpSignal = null, clampDefault = false,
    ).export()
}

private suspend fun runNodeExec(
    host: dynamic,
    command: String,
    args: dynamic,
    cwd: String,
    timeoutMs: Double?,
    maxBuffer: Int,
    nativeSignal: dynamic,
    kmpSignal: AbortSignal?,
    clampDefault: Boolean,
): ExecResult = coroutineScope {
    val limit = maxStringLength(host)
    val cap = if (clampDefault && maxBuffer == DEFAULT_EXEC_MAX_BUFFER) minOf(maxBuffer, limit) else maxBuffer
    if (cap < 0 || cap > limit) throwRange(limit)

    val spawn = host.spawn ?: host.child_process?.spawn
    if (jsTypeOf(spawn) != "function") error("Node spawn host is required")
    val decoderCtor = host.StringDecoder ?: host.string_decoder?.StringDecoder
    if (jsTypeOf(decoderCtor) != "function") error("Node StringDecoder host is required")

    val proc = spawn(command, args, json(
        "cwd" to cwd, "shell" to false, "stdio" to arrayOf("ignore", "pipe", "pipe"),
    ))

    var stdout = ""
    var stderr = ""
    val stdoutDecoder = newDecoder(decoderCtor)
    val stderrDecoder = newDecoder(decoderCtor)
    val budget = ExecBudget(cap)
    var killed = false
    var timeoutId: dynamic = undefined
    var forceKillId: dynamic = undefined
    var abortWatch: Job? = null

    fun killProcess() {
        if (killed) return
        killed = true
        proc.kill("SIGTERM")
        forceKillId = jsSetTimeout({
            if (proc.exitCode == null && proc.signalCode == null) proc.kill("SIGKILL")
        }, FORCE_KILL_DELAY_MS)
    }

    val onAbort: () -> Unit = { killProcess() }
    if (nativeSignal != null) {
        if (nativeSignal.aborted == true) killProcess()
        else nativeSignal.addEventListener("abort", onAbort, js("({once:true})"))
    } else if (kmpSignal != null) {
        if (kmpSignal.aborted) killProcess()
        else abortWatch = launch {
            while (isActive) {
                if (kmpSignal.aborted) {
                    killProcess()
                    break
                }
                delay(ABORT_POLL_MS)
            }
        }
    }

    if (timeoutMs != null && timeoutMs > 0) {
        timeoutId = jsSetTimeout({ killProcess() }, timeoutMs)
    }

    fun takeChunk(data: dynamic, decoder: dynamic, stderrStream: Boolean) {
        if (budget.truncated) return
        val length = (data.length as Number).toInt()
        // take() returns the accepted prefix length of this chunk.
        val keep = budget.take(length)
        if (keep > 0) {
            val chunk = if (keep == length) data else data.subarray(0, keep)
            val text = decoder.write(chunk) as String
            if (stderrStream) stderr += text else stdout += text
        }
        if (budget.truncated) {
            try { proc.stdout?.destroy() } catch (_: dynamic) {}
            try { proc.stderr?.destroy() } catch (_: dynamic) {}
            killProcess()
        }
    }

    proc.stdout?.on("data", { data: dynamic -> takeChunk(data, stdoutDecoder, false) })
    proc.stderr?.on("data", { data: dynamic -> takeChunk(data, stderrDecoder, true) })

    var code: Int? = null
    try {
        code = waitForChildProcess(proc)
    } catch (failure: JsExecFailure) {
        val error = failure.error
        if (!isJsError(error)) throw failure
        code = 1
        if (stderr.isEmpty()) stderr = error.message as? String ?: ""
    } finally {
        abortWatch?.cancel()
        jsClearTimeout(timeoutId)
        jsClearTimeout(forceKillId)
        nativeSignal?.removeEventListener("abort", onAbort)
    }

    val truncated = budget.truncated
    if (!truncated) {
        stdout += stdoutDecoder.end() as String
        stderr += stderrDecoder.end() as String
    }

    val signalCode = proc.signalCode
    val mapped = when {
        code != null -> code
        signalCode != null -> 128 + signalNumber(host, signalCode)
        else -> 1
    }
    ExecResult(
        stdout = stdout,
        stderr = stderr,
        code = if (truncated && mapped == 0) 1 else mapped,
        killed = killed,
        truncated = truncated,
    )
}

/** Match Pi waitForChildProcess: do not hang on inherited pipes held by descendants. */
private suspend fun waitForChildProcess(child: dynamic): Int? {
    val done = CompletableDeferred<Int?>()
    var settled = false
    var exited = false
    var exitCode: Int? = null
    var idleId: dynamic = undefined
    var stdoutEnded = child.stdout == null
    var stderrEnded = child.stderr == null

    fun clearIdle() {
        jsClearTimeout(idleId)
        idleId = undefined
    }

    fun cleanup() {
        clearIdle()
    }

    fun finalize(code: Int?) {
        if (settled) return
        settled = true
        cleanup()
        try { child.stdout?.destroy() } catch (_: dynamic) {}
        try { child.stderr?.destroy() } catch (_: dynamic) {}
        done.complete(code)
    }

    fun maybeFinalizeAfterExit() {
        if (!exited || settled) return
        if (stdoutEnded && stderrEnded) finalize(exitCode)
    }

    fun armIdle() {
        clearIdle()
        idleId = jsSetTimeout({ finalize(exitCode) }, EXIT_STDIO_GRACE_MS)
    }

    val onData: (dynamic) -> Unit = {
        if (exited && !settled) armIdle()
    }
    val onStdoutEnd: () -> Unit = {
        stdoutEnded = true
        maybeFinalizeAfterExit()
    }
    val onStderrEnd: () -> Unit = {
        stderrEnded = true
        maybeFinalizeAfterExit()
    }
    val onError: (dynamic) -> Unit = { err ->
        if (!settled) {
            settled = true
            cleanup()
            done.completeExceptionally(JsExecFailure(err))
        }
    }
    val onExit: (Int?, dynamic) -> Unit = { code, _ ->
        exited = true
        exitCode = code
        maybeFinalizeAfterExit()
        if (!settled) armIdle()
    }
    val onClose: (Int?, dynamic) -> Unit = { code, _ ->
        finalize(code)
    }

    child.stdout?.once("end", onStdoutEnd)
    child.stderr?.once("end", onStderrEnd)
    child.stdout?.on("data", onData)
    child.stderr?.on("data", onData)
    child.once("error", onError)
    child.once("exit", onExit)
    child.once("close", onClose)
    return done.await()
}

private class JsExecFailure(val error: dynamic) : Exception(error?.message as? String)

private fun ExecResult.export(): dynamic = json(
    "stdout" to stdout, "stderr" to stderr, "code" to code, "killed" to killed, "truncated" to truncated,
)

private fun missing(value: dynamic): Boolean = value == null || value === undefined

private fun maxStringLength(host: dynamic): Int {
    val raw = host.buffer?.constants?.MAX_STRING_LENGTH
        ?: host.constants?.MAX_STRING_LENGTH
        ?: host.MAX_STRING_LENGTH
        ?: error("Node buffer MAX_STRING_LENGTH is required")
    return (raw as Number).toInt()
}

private fun readMaxBuffer(raw: dynamic, limit: Int): Int {
    val integer = js("(function(v){ return Number.isInteger(v); })")(raw) as Boolean
    val value = (raw as? Number)?.toDouble() ?: Double.NaN
    if (!integer || value < 0 || value > limit) throwRange(limit)
    return value.toInt()
}

private fun throwRange(limit: Int): Nothing {
    throw js("new RangeError('maxBuffer must be an integer between 0 and ' + limit + ' bytes')")
}

private fun newDecoder(ctor: dynamic): dynamic =
    js("(function(C){ return new C('utf8'); })")(ctor)

private fun signalNumber(host: dynamic, signalCode: dynamic): Int {
    val table = host.signals ?: host.os?.constants?.signals ?: host.osConstants?.signals
    val number = if (table == null) null else table[signalCode]
    return (number as? Number)?.toInt() ?: 0
}

private fun isJsError(value: dynamic): Boolean =
    js("(function(v){ return typeof Error !== 'undefined' && v instanceof Error; })")(value) as Boolean

private fun jsSetTimeout(handler: () -> Unit, ms: Number): dynamic = js("setTimeout")(handler, ms)

private fun jsClearTimeout(id: dynamic) {
    if (!missing(id)) js("clearTimeout")(id)
}
