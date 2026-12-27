package cc.unitmesh.autodev.coding

import kotlinx.coroutines.*

/** Scope asynchronous input handlers to the current admission, even before the agent owns a signal. */
internal class JsPendingInputs {
    private class Withdrawn : CancellationException("Input cancelled")
    private val jobs = mutableSetOf<Job>()
    val busy get() = jobs.isNotEmpty()

    suspend fun <T> prepare(block: suspend () -> T): T? = try {
        coroutineScope {
            val task = coroutineContext.job
            jobs.add(task)
            try {
                block().also { task.ensureActive() }
            } finally {
                jobs.remove(task)
            }
        }
    } catch (_: Withdrawn) {
        null
    }

    fun cancel() {
        for (job in jobs.toList()) job.cancel(Withdrawn())
    }

    suspend fun await() {
        while (jobs.isNotEmpty()) jobs.toList().joinAll()
    }
}
