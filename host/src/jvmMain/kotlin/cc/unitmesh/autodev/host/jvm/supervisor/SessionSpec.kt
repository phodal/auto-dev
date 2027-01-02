package cc.unitmesh.autodev.host.jvm.supervisor

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.coding.compaction.CompactionSettings
import cc.unitmesh.autodev.durable.ReplayPolicy
import cc.unitmesh.autodev.durable.workflow.Phase
import cc.unitmesh.autodev.durable.workflow.WorkflowPlan
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionEnv
import cc.unitmesh.autodev.host.Registration
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** Trusted, immutable configuration references. Credentials and executable capabilities stay in the factory. */
@Serializable
data class SessionSpec(
    val sessionId: String,
    val principal: String,
    val target: String,
    val workspace: String,
    val workspaceVersion: String,
    val modelRef: String,
    val policyRef: String,
    val approvalTimeoutMillis: Long? = null,
    val maxAttempts: Int = 3,
    @Required val version: Int = 1,
) {
    init {
        require(version == 1 && maxAttempts > 0)
        require(listOf(sessionId, principal, target, workspace, workspaceVersion, modelRef, policyRef).none { it.isBlank() })
        require(approvalTimeoutMillis == null || approvalTimeoutMillis > 0)
    }

    internal val binding get() = ExecutionBinding(principal, sessionId, target, workspace)
    internal fun plan() = WorkflowPlan("session-delivery", version, buildList {
        approvalTimeoutMillis?.let { add(Phase.Approval(APPROVAL, it)) }
        // Only redelivery of the same guarded request is safe. Individual writes keep their own receipts.
        add(Phase.Step(DELIVER, ReplayPolicy.SAFE, maxAttempts))
    })
}

internal const val APPROVAL = "approve-request"
internal const val DELIVER = "deliver"

/** Resolve the current policy, allowed model and exact workspace version on each dispatch. */
fun interface HostFactory {
    suspend fun resolve(spec: SessionSpec): HostCapabilities
}

/** The supervisor supplies the session manager, lease and receipts. A factory cannot replace those. */
class HostCapabilities(
    val model: Model,
    val stream: ModelStream,
    val tools: List<Registration>,
    val authorizer: Authorizer,
    val environment: ExecutionEnv? = null,
    val systemPrompt: String? = null,
    val options: JsonObject = JsonObject(emptyMap()),
    val automaticCompaction: CompactionSettings? = null,
    private val release: () -> Unit = {},
) : AutoCloseable {
    override fun close() = release()
}
