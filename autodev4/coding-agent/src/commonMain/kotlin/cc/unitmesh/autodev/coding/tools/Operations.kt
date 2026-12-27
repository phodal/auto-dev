package cc.unitmesh.autodev.coding.tools

import cc.unitmesh.autodev.ai.AbortSignal
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Host binds workspace, identity and policy. Check cancellation during I/O and before committing. */
data class OperationContext(val callId: String, val signal: AbortSignal) {
    suspend fun checkActive() {
        currentCoroutineContext().ensureActive()
        check(!signal.aborted) { "Operation aborted" }
    }
}

/** Paths are untrusted, as supplied. Preserve BOM and line endings, reject non-text input. */
interface FileOperations {
    suspend fun read(path: String, context: OperationContext): String

    /**
     * Binary contents after the same path and access checks as [read].
     * Default encodes the text result as UTF-8 so existing hosts keep working.
     */
    suspend fun readBytes(path: String, context: OperationContext): ByteArray =
        read(path, context).encodeToByteArray()

    /**
     * Null expectedContent means create parents and create/overwrite.
     * Otherwise atomically replace only if the file still equals expectedContent, or throw.
     */
    suspend fun write(path: String, content: String, expectedContent: String?, context: OperationContext)
}

fun interface ProcessOperations {
    /**
     * Emit complete Unicode characters from stdout and stderr serially in arrival order.
     * Enforce the timeout and cancellation in the host, stop and drain before returning.
     * Throw a regular exception on launch failure or timeout. Reserve CancellationException
     * for cancellation. A null exit code signals abnormal termination.
     */
    suspend fun run(
        command: String,
        timeoutSeconds: Double?,
        context: OperationContext,
        emit: suspend (String) -> Unit
    ): Int?
}

data class DirectoryEntry(val name: String, val isDirectory: Boolean)
data class GrepQuery(
    val pattern: String, val glob: String?, val ignoreCase: Boolean, val literal: Boolean, val contextLines: Int
)
data class GrepLine(val path: String, val lineNumber: Int, val text: String, val isMatch: Boolean = true)

/** Searches respect ignore rules. Return relative paths and at most maxResults hits, including grep context separately. */
interface SearchOperations {
    suspend fun list(path: String, context: OperationContext): List<DirectoryEntry>
    suspend fun find(path: String, pattern: String, maxResults: Int, context: OperationContext): List<String>
    suspend fun grep(path: String, query: GrepQuery, maxResults: Int, context: OperationContext): List<GrepLine>

    /** Stream find hits. Default walks [find] so existing hosts keep working. */
    suspend fun visitFind(
        path: String, pattern: String, maxResults: Int, context: OperationContext,
        visit: suspend (String) -> Boolean
    ) {
        for (name in find(path, pattern, maxResults, context)) {
            context.checkActive()
            if (!visit(name)) return
        }
    }

    /** Stream grep rows. Default walks [grep] so existing hosts keep working. */
    suspend fun visitGrep(
        path: String, query: GrepQuery, maxResults: Int, context: OperationContext,
        visit: suspend (GrepLine) -> Boolean
    ) {
        for (line in grep(path, query, maxResults, context)) {
            context.checkActive()
            if (!visit(line)) return
        }
    }
}
