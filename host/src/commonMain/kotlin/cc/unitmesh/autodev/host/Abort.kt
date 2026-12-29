package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.agent.ToolExecutionRefused
import cc.unitmesh.autodev.ai.AbortSignal
import kotlinx.coroutines.*

/** Release a suspended host callback on stop without cancelling the enclosing agent's final events. */
internal suspend fun <T> AbortSignal.awaitCallback(callback: suspend () -> T): T {
    if (aborted) throw ToolExecutionRefused("Operation aborted")
    return try {
        coroutineScope {
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                awaitAbort()
                this@coroutineScope.cancel("Operation aborted")
            }
            try {
                callback().also { if (aborted) throw ToolExecutionRefused("Operation aborted") }
            } finally {
                watcher.cancel()
            }
        }
    } catch (failure: CancellationException) {
        currentCoroutineContext().ensureActive()
        throw ToolExecutionRefused(if (aborted) "Operation aborted" else "Callback cancelled", failure)
    }
}

/** Offer cleanup events after stop without letting another suspended listener pin the run. */
internal suspend fun AbortSignal.awaitObserver(callback: suspend () -> Unit) {
    if (aborted) {
        // Give observers dispatched off the agent thread a bounded opportunity to see cleanup.
        withTimeoutOrNull(100) { callback() }
        return
    }
    try {
        awaitCallback(callback)
    } catch (failure: ToolExecutionRefused) {
        currentCoroutineContext().ensureActive()
        if (!aborted) throw failure
    }
}
