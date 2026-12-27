package cc.unitmesh.autodev.host.jvm.plugins

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException

/**
 * Isolate uncontrolled Java plugin callbacks from the Kotlin Exception pipeline.
 * Non-fatal Errors such as AssertionError and LinkageError become IllegalStateException,
 * matching JS callJs. Coroutine cancellation, ThreadDeath and VirtualMachineError stay intact.
 */
@Suppress("DEPRECATION")
internal fun pluginFailure(failure: Throwable): Throwable {
    val cause = unwrapJavaFailure(failure)
    return when {
        cause is CancellationException -> cause
        cause is ThreadDeath || cause is VirtualMachineError -> cause
        cause is Exception -> cause
        else -> IllegalStateException(cause.message ?: cause.toString(), cause)
    }
}

internal inline fun <T> callJava(block: () -> T): T {
    try {
        return block()
    } catch (failure: Throwable) {
        throw pluginFailure(failure)
    }
}

internal suspend fun <T> CompletionStage<T>.awaitJava(): T {
    try {
        return await()
    } catch (failure: Throwable) {
        throw pluginFailure(failure)
    }
}

private fun unwrapJavaFailure(failure: Throwable): Throwable {
    var current = failure
    val seen = HashSet<Throwable>()
    while (seen.add(current)) {
        val next = when (current) {
            is CompletionException, is ExecutionException -> current.cause
            else -> null
        } ?: break
        current = next
    }
    return current
}
