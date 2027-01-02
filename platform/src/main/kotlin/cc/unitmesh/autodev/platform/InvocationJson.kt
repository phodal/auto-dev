package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.durable.WorkerInvocation
import kotlinx.serialization.json.JsonObject

internal fun WorkerInvocation.viewJson(): JsonObject = jsonOf(
    "invocation_id" to invocationId,
    "session_id" to sessionId,
    "agent_id" to agentId,
    "call_id" to callId,
    "kind" to kind,
    "state" to state.name,
    "input_summary" to inputSummary,
    "started_at" to startedAtMillis,
    "ended_at" to endedAtMillis,
    "exit_code" to exitCode,
    "output_summary" to outputSummary,
    "error" to error,
)
