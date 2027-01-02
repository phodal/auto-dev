package cc.unitmesh.autodev.worker

import cc.unitmesh.autodev.durable.InvocationState
import cc.unitmesh.autodev.durable.InvocationStore
import cc.unitmesh.autodev.durable.WorkerInvocation
import cc.unitmesh.autodev.durable.summarizeInvocationText
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
data class InvocationView(
    val invocationId: String,
    val sessionId: String? = null,
    val agentId: String? = null,
    val callId: String? = null,
    val kind: String,
    val state: String,
    val inputSummary: String,
    val startedAtMillis: Long,
    val endedAtMillis: Long? = null,
    val exitCode: Int? = null,
    val outputSummary: String? = null,
    val error: String? = null,
)

@Serializable
data class InvocationListResponse(val invocations: List<InvocationView>)

internal fun WorkerInvocation.view() = InvocationView(
    invocationId, sessionId, agentId, callId, kind, state.name, inputSummary,
    startedAtMillis, endedAtMillis, exitCode, outputSummary, error,
)

internal fun resolveInvocationId(invocationId: String?, callId: String?): String {
    val supplied = invocationId?.takeIf { it.isNotBlank() && it != "worker" }
    return supplied ?: UUID.randomUUID().toString()
}

internal suspend fun <T> InvocationStore.record(
    invocationId: String,
    kind: String,
    inputSummary: String,
    sessionId: String? = null,
    agentId: String? = null,
    callId: String? = null,
    block: suspend () -> Pair<T, Finish>,
): T {
    val existing = get(invocationId)
    if (existing != null) {
        error("Invocation $invocationId is ${existing.state}")
    }
    start(
        WorkerInvocation(
            invocationId = invocationId,
            sessionId = sessionId,
            agentId = agentId,
            callId = callId,
            kind = kind,
            state = InvocationState.RUNNING,
            inputSummary = summarizeInvocationText(inputSummary) ?: "",
            startedAtMillis = System.currentTimeMillis(),
        )
    )
    return try {
        val (value, finish) = block()
        finish(
            invocationId,
            finish.state,
            System.currentTimeMillis(),
            finish.exitCode,
            summarizeInvocationText(finish.outputSummary),
            summarizeInvocationText(finish.error),
        )
        value
    } catch (cancelled: CancellationException) {
        finish(
            invocationId,
            InvocationState.UNKNOWN,
            System.currentTimeMillis(),
            error = "Invocation was cancelled before a durable result was recorded",
        )
        throw cancelled
    } catch (failure: Exception) {
        val cancelled = failure.message == "Operation aborted"
        finish(
            invocationId,
            if (cancelled) InvocationState.CANCELLED else InvocationState.FAILED,
            System.currentTimeMillis(),
            error = failure.message ?: "invocation failed",
        )
        throw failure
    }
}

internal data class Finish(
    val state: InvocationState,
    val exitCode: Int? = null,
    val outputSummary: String? = null,
    val error: String? = null,
)
