package cc.unitmesh.autodev.host.jvm.plugins

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.plugins.PluginCommandCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import java.util.concurrent.CompletionStage

/**
 * Return promptly. The stage resolves to the command result text.
 * Stop work when isAborted() becomes true. Cancelling a future need not interrupt its worker.
 */
fun interface JavaCommand {
    fun execute(call: JavaCommandCall): CompletionStage<String>
}

interface JavaCommandCall {
    val args: String
    val binding: ExecutionBinding
    val attemptId: String
    val signal: AbortSignal
    val isAborted: Boolean
}

internal suspend fun JavaCommand.invokeJavaCommand(call: PluginCommandCall): String {
    val job = currentCoroutineContext().job
    val javaCall = object : JavaCommandCall {
        override val args = call.args
        override val binding = call.binding
        override val attemptId = call.attemptId
        override val signal = call.signal
        override val isAborted get() = call.signal.aborted || job.isCancelled
    }

    // ExecutionHost owns stop and cancellation. Awaiting also cancels the Java future.
    val result = try {
        callJava { execute(javaCall) }.awaitJava()
    } catch (failure: CancellationException) {
        currentCoroutineContext().ensureActive()
        error("Operation aborted")
    }
    return checkNotNull(result) { "Missing command result" }
}
