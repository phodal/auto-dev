package cc.unitmesh.autodev.durable

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class InvocationState {
    RUNNING, COMPLETED, FAILED, UNKNOWN, CANCELLED;

    companion object {
        fun parse(value: String): InvocationState =
            entries.firstOrNull { it.name == value } ?: error("Unknown invocation state $value")
    }
}

/** Durable record of one remote or local worker invocation. Authorization stays on the host. */
data class WorkerInvocation(
    val invocationId: String,
    val sessionId: String? = null,
    val agentId: String? = null,
    val callId: String? = null,
    val kind: String,
    val state: InvocationState,
    val inputSummary: String,
    val startedAtMillis: Long,
    val endedAtMillis: Long? = null,
    val exitCode: Int? = null,
    val outputSummary: String? = null,
    val error: String? = null,
) {
    init {
        require(invocationId.isNotBlank()) { "invocationId is required" }
        require(kind.isNotBlank()) { "kind is required" }
    }
}

/**
 * Invocation journal. This store does not grant session leases or execution rights.
 * After a worker restart, leftover RUNNING rows must become UNKNOWN.
 */
interface InvocationStore : AutoCloseable {
    suspend fun start(invocation: WorkerInvocation)
    suspend fun finish(
        invocationId: String,
        state: InvocationState,
        endedAtMillis: Long,
        exitCode: Int? = null,
        outputSummary: String? = null,
        error: String? = null,
    )
    suspend fun get(invocationId: String): WorkerInvocation?
    suspend fun listBySession(sessionId: String): List<WorkerInvocation>
    suspend fun listByAgent(agentId: String): List<WorkerInvocation>
    suspend fun recoverInFlight(nowMillis: Long): Int
}

class MemoryInvocationStore : InvocationStore {
    private val lock = Mutex()
    private val records = linkedMapOf<String, WorkerInvocation>()

    override suspend fun start(invocation: WorkerInvocation) = lock.withLock {
        require(invocation.state == InvocationState.RUNNING) { "New invocations must start as RUNNING" }
        check(invocation.invocationId !in records) { "Invocation ${invocation.invocationId} already exists" }
        records[invocation.invocationId] = invocation
    }

    override suspend fun finish(
        invocationId: String,
        state: InvocationState,
        endedAtMillis: Long,
        exitCode: Int?,
        outputSummary: String?,
        error: String?,
    ) = lock.withLock {
        require(state != InvocationState.RUNNING) { "Finished invocations cannot stay RUNNING" }
        val current = checkNotNull(records[invocationId]) { "Unknown invocation $invocationId" }
        if (current.state != InvocationState.RUNNING) return@withLock
        records[invocationId] = current.copy(
            state = state,
            endedAtMillis = endedAtMillis,
            exitCode = exitCode,
            outputSummary = outputSummary,
            error = error,
        )
    }

    override suspend fun get(invocationId: String): WorkerInvocation? = lock.withLock { records[invocationId] }

    override suspend fun listBySession(sessionId: String): List<WorkerInvocation> = lock.withLock {
        records.values.filter { it.sessionId == sessionId }
    }

    override suspend fun listByAgent(agentId: String): List<WorkerInvocation> = lock.withLock {
        records.values.filter { it.agentId == agentId }
    }

    override suspend fun recoverInFlight(nowMillis: Long): Int = lock.withLock {
        var changed = 0
        for ((id, current) in records) {
            if (current.state != InvocationState.RUNNING) continue
            records[id] = current.copy(
                state = InvocationState.UNKNOWN,
                endedAtMillis = nowMillis,
                error = current.error ?: "Worker restarted while the invocation was in flight",
            )
            changed++
        }
        changed
    }

    override fun close() = Unit
}

fun summarizeInvocationText(value: String?, limit: Int = 512): String? {
    if (value == null) return null
    if (value.length <= limit) return value
    return value.take(limit) + "…"
}
