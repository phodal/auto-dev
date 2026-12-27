package cc.unitmesh.autodev.host.jvm.plugins

import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.agent.ToolUpdate
import cc.unitmesh.autodev.ai.AbortSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

/**
 * Return promptly. The stage resolves to Pi ToolResult JSON, just like update().
 * Stop work when isAborted() becomes true. Cancelling a future need not interrupt its worker.
 */
fun interface JavaTool {
    fun execute(call: JavaToolCall): CompletionStage<String>
}

interface JavaToolCall {
    val id: String
    val argumentsJson: String
    val isAborted: Boolean

    /** May be called from any thread before the stage settles. */
    fun update(toolResultJson: String)

    companion object {
        @JvmStatic
        fun text(value: String): String = ToolResult.text(value).fields.toString()
    }
}

private fun decodeResult(json: String): ToolResult {
    val fields = Json.parseToJsonElement(json)
    require(fields is JsonObject && fields["content"] is JsonArray) { "Expected ToolResult with a content array" }
    return ToolResult(fields)
}

private fun failedJavaStage(failure: Throwable, updates: Channel<String>): CompletableFuture<String> {
    val mapped = pluginFailure(failure)
    if (mapped !is Exception) {
        updates.cancel()
        throw mapped
    }
    return CompletableFuture<String>().also { it.completeExceptionally(mapped) }
}

internal suspend fun JavaTool.invokeTool(
    id: String, arguments: JsonObject, signal: AbortSignal, update: ToolUpdate
): ToolResult = coroutineScope {
    val job = coroutineContext.job
    val updates = Channel<String>(Channel.UNLIMITED)
    val call = object : JavaToolCall {
        override val id = id
        override val argumentsJson = arguments.toString()
        override val isAborted get() = signal.aborted || job.isCancelled

        override fun update(toolResultJson: String) {
            if (!isAborted) updates.trySend(toolResultJson)
        }
    }

    ensureActive()
    check(!signal.aborted) { "Operation aborted" }
    val future = try {
        execute(call).toCompletableFuture()
    } catch (failure: Throwable) {
        // Synchronous failures can also follow valid updates.
        failedJavaStage(failure, updates)
    }
    val abort = launch(start = CoroutineStart.UNDISPATCHED) {
        signal.awaitAbort()
        updates.close()
    }
    try {
        // Closing preserves queued updates and rejects late ones. Only the caller invokes the suspend sink.
        future.whenComplete { _, _ -> updates.close() }
        for (partial in updates) {
            ensureActive()
            check(!signal.aborted) { "Operation aborted" }
            update(decodeResult(partial))
        }
        ensureActive()
        check(!signal.aborted) { "Operation aborted" }
        val result = try {
            future.getNow(null)
        } catch (failure: Throwable) {
            // A cancelled Java stage is a tool failure, not cancellation of the agent's coroutine.
            val cause = pluginFailure(failure)
            if (cause is CancellationException) error("Operation aborted")
            throw cause
        }
        decodeResult(checkNotNull(result) { "Missing ToolResult" })
    } finally {
        abort.cancel()
        updates.cancel()
        if (!future.isDone) future.cancel(true)
    }
}
