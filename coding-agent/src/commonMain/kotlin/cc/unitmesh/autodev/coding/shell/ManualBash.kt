package cc.unitmesh.autodev.coding.shell

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.coding.tools.ProcessOperations
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

data class BashResult(
    val output: String,
    val exitCode: Int?,
    val cancelled: Boolean,
    val truncated: Boolean,
    val fullOutputPath: String? = null,
    val fullOutputError: String? = null
)

/** One private log per execution. Discard partial files on failure or close(false). */
interface BashLog {
    fun write(text: String)
    fun close(keep: Boolean): String?
}

/** Session-owned manual commands. The host decides when to journal each result. */
class ManualBash(private val openLog: (() -> BashLog)? = null) {
    private class Run(val signal: AbortSignal, val interrupt: () -> Unit)

    private val active = MutableStateFlow(emptySet<Run>())
    private val nextId = MutableStateFlow(1L)
    val isBashRunning get() = active.value.isNotEmpty()

    fun abortBash() {
        for (run in active.value) {
            run.signal.abort()
            run.interrupt()
        }
    }

    suspend fun executeBash(
        command: String,
        operations: ProcessOperations,
        onChunk: (String) -> Unit = {},
        record: suspend (BashResult) -> Unit = {}
    ): BashResult = execute(onChunk, record) { context, emit ->
        operations.run(command, null, context) { emit(it) }
    }

    // Callback-based hosts need a synchronous sink and synchronous native abort notification.
    internal suspend fun execute(
        onChunk: (String) -> Unit,
        record: suspend (BashResult) -> Unit,
        signal: AbortSignal = AbortSignal(),
        interrupt: (() -> Unit)? = null,
        start: suspend (OperationContext, (String) -> Unit) -> Int?
    ): BashResult {
        val context = OperationContext("bash-${nextId.getAndUpdate { it + 1 }}", signal)
        val output = BashOutput(openLog, onChunk)
        var registered: Run? = null
        try {
            val code = try {
                coroutineScope {
                    val job = coroutineContext.job
                    val run = Run(signal, interrupt ?: { job.cancel() })
                    registered = run
                    active.update { it + run }
                    context.checkActive()
                    start(context, output::append)
                }
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (!signal.aborted) throw failure
                null
            }
            val result = output.finish(code, signal.aborted)
            record(result)
            return result
        } finally {
            registered?.let { run -> active.update { it - run } }
            output.discard()
        }
    }
}
