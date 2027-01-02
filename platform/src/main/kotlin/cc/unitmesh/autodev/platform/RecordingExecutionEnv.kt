package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.coding.tools.DirectoryEntry
import cc.unitmesh.autodev.coding.tools.FileOperations
import cc.unitmesh.autodev.coding.tools.GrepLine
import cc.unitmesh.autodev.coding.tools.GrepQuery
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.coding.tools.ProcessOperations
import cc.unitmesh.autodev.coding.tools.SearchOperations
import cc.unitmesh.autodev.durable.InvocationState
import cc.unitmesh.autodev.durable.InvocationStore
import cc.unitmesh.autodev.durable.WorkerInvocation
import cc.unitmesh.autodev.durable.summarizeInvocationText
import cc.unitmesh.autodev.host.EnvironmentCapabilities
import cc.unitmesh.autodev.host.ExecutionEnv
import kotlinx.coroutines.CancellationException
import java.util.UUID

/** Record local and remote machine invocations without taking session execution authority. */
class RecordingExecutionEnv(
    private val inner: ExecutionEnv,
    private val store: InvocationStore,
    private val sessionId: String,
    private val agentId: String,
) : ExecutionEnv {
    override val target: String get() = inner.target
    override val capabilities: EnvironmentCapabilities get() = inner.capabilities
    override val files: FileOperations = object : FileOperations {
        override suspend fun read(path: String, context: OperationContext) =
            record("files.read", path, context) {
                val text = inner.files.read(path, context)
                text to text
            }
        override suspend fun readBytes(path: String, context: OperationContext) =
            record("files.readBytes", path, context) { inner.files.readBytes(path, context) to "bytes" }
        override suspend fun write(path: String, content: String, expectedContent: String?, context: OperationContext) {
            record("files.write", "$path bytes=${content.length}", context) {
                inner.files.write(path, content, expectedContent, context)
                Unit to "wrote $path"
            }
        }
    }
    override val search: SearchOperations = object : SearchOperations {
        override suspend fun list(path: String, context: OperationContext): List<DirectoryEntry> =
            record("search.list", path, context) { inner.search.list(path, context).let { it to "entries=${it.size}" } }
        override suspend fun find(path: String, pattern: String, maxResults: Int, context: OperationContext) =
            record("search.find", "$path $pattern", context) {
                inner.search.find(path, pattern, maxResults, context).let { it to "paths=${it.size}" }
            }
        override suspend fun grep(path: String, query: GrepQuery, maxResults: Int, context: OperationContext): List<GrepLine> =
            record("search.grep", "$path ${query.pattern}", context) {
                inner.search.grep(path, query, maxResults, context).let { it to "hits=${it.size}" }
            }
    }
    override val process: ProcessOperations? = inner.process?.let { process ->
        ProcessOperations { command, timeout, context, emit ->
            record("process.run", command, context) {
                val output = StringBuilder()
                val code = process.run(command, timeout, context) { chunk ->
                    output.append(chunk)
                    emit(chunk)
                }
                code to output.toString()
            }
        }
    }

    private suspend fun <T> record(
        kind: String,
        input: String,
        context: OperationContext,
        block: suspend () -> Pair<T, String>,
    ): T {
        val invocationId = UUID.randomUUID().toString()
        store.start(
            WorkerInvocation(
                invocationId = invocationId,
                sessionId = sessionId,
                agentId = agentId,
                callId = context.callId,
                kind = kind,
                state = InvocationState.RUNNING,
                inputSummary = summarizeInvocationText(input) ?: kind,
                startedAtMillis = System.currentTimeMillis(),
            )
        )
        return try {
            val (value, output) = block()
            store.finish(invocationId, InvocationState.COMPLETED, System.currentTimeMillis(), outputSummary = summarizeInvocationText(output))
            value
        } catch (cancelled: CancellationException) {
            store.finish(
                invocationId, InvocationState.UNKNOWN, System.currentTimeMillis(),
                error = "Invocation was cancelled before a durable result was recorded",
            )
            throw cancelled
        } catch (failure: Exception) {
            store.finish(
                invocationId, InvocationState.FAILED, System.currentTimeMillis(),
                error = failure.message ?: "invocation failed",
            )
            throw failure
        }
    }
}
