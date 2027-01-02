package cc.unitmesh.autodev.durable.workflow

import cc.unitmesh.autodev.durable.DocumentRef
import cc.unitmesh.autodev.durable.DurableStore
import cc.unitmesh.autodev.durable.DurableTransaction
import cc.unitmesh.autodev.durable.ReplayPolicy
import cc.unitmesh.autodev.durable.SessionLease
import kotlinx.serialization.Required
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** A short, versioned sequence. The host still owns the model/tool loop and its journal. */
@Serializable
data class WorkflowPlan(val name: String, val version: Int, val phases: List<Phase>) {
    init {
        require(name.isNotBlank() && version > 0 && phases.isNotEmpty())
        require(phases.all { it.key.isNotBlank() } && phases.distinctBy { it.key }.size == phases.size)
    }
}

@Serializable
sealed interface Phase {
    val key: String

    @Serializable
    @SerialName("step")
    data class Step(
        override val key: String,
        val replay: ReplayPolicy = ReplayPolicy.AT_MOST_ONCE,
        val maxAttempts: Int = 3,
    ) : Phase {
        init { require(maxAttempts > 0) }
    }

    @Serializable
    @SerialName("approval")
    data class Approval(override val key: String, val timeoutMillis: Long) : Phase {
        init { require(timeoutMillis > 0) }
    }
}

@Serializable
enum class RunStatus {
    READY, RUNNING, VERIFYING, WAITING, COMPLETED, DENIED, TIMED_OUT, UNKNOWN, CANCELLED, FAILED;

    val terminal get() = this !in setOf(READY, RUNNING, VERIFYING, WAITING)
}

@Serializable
data class Decision(val id: String, val approved: Boolean) {
    init { require(id.isNotBlank()) }
}

/** Keep identifiers or small results here. Full messages, files and receipts stay in their own stores. */
@Serializable
data class Checkpoint(
    val plan: WorkflowPlan,
    val input: JsonObject,
    val phase: String,
    val status: RunStatus,
    val generation: Long = 0,
    val attempt: Int = 0,
    val untilMillis: Long? = null,
    val results: Map<String, JsonObject> = emptyMap(),
    val decisions: Map<String, Decision> = emptyMap(),
    @Required val schema: Int = 1,
)

/** Only Execute may start an external effect. Verify may look up existing evidence only. */
sealed interface Dispatch {
    val ref: DocumentRef
    val state: Checkpoint
    data class Execute(override val ref: DocumentRef, override val state: Checkpoint) : Dispatch
    data class Verify(override val ref: DocumentRef, override val state: Checkpoint) : Dispatch
}

enum class Delivery { ACCEPTED, DUPLICATE, CLOSED }

/**
 * One fenced transaction per transition. Dispatch happens after claim returns, never under a DB lock.
 * A new owner resumes from an explicit checkpoint. Neither coroutine stacks nor user code are replayed.
 */
class DurableWorkflow(
    private val store: DurableStore,
    private val lease: SessionLease,
    id: String,
    private val plan: WorkflowPlan,
    private val onTransition: DurableTransaction.(Checkpoint) -> Unit = {},
    private val nowMillis: (() -> Long)? = null,
) {
    private val ref = DocumentRef(KIND, lease.sessionId, id)

    suspend fun start(input: JsonObject): Checkpoint = store.commit(lease) {
        val previous = document(ref)?.let(::decode)
        if (previous != null) {
            require(previous.input == input) { "Workflow id already bound to different input" }
            return@commit previous
        }
        save(enter(Checkpoint(plan, input, plan.phases.first().key, RunStatus.READY), plan.phases.first()))
    }

    suspend fun snapshot(): Checkpoint? = store.readDocument(lease.sessionId, ref)?.let(::decode)

    /** A last delivery may already have committed its result. Verification never grants another execution. */
    suspend fun claim(verifyExhausted: Boolean = false): Dispatch? = store.commit(lease) {
        val current = load()
        if (current.status.terminal) return@commit null
        if (current.status == RunStatus.WAITING) {
            expireIfDue(current)
            return@commit null
        }
        val step = plan.phases.single { it.key == current.phase } as Phase.Step
        val recovering = current.status != RunStatus.READY
        if (recovering && current.generation == lease.token.value) return@commit null
        val verify = recovering && (step.replay == ReplayPolicy.AT_MOST_ONCE ||
            (verifyExhausted && current.attempt >= step.maxAttempts))
        if (current.attempt >= step.maxAttempts && !verify) {
            save(current.copy(status = RunStatus.FAILED))
            return@commit null
        }
        val owned = save(current.copy(
            status = if (verify) RunStatus.VERIFYING else RunStatus.RUNNING,
            generation = lease.token.value,
            attempt = if (verify) current.attempt else current.attempt + 1,
        ))
        if (verify) Dispatch.Verify(ref, owned) else Dispatch.Execute(ref, owned)
    }

    /** Call only with a confirmed result. Evidence mutations are part of the same commit. */
    suspend fun complete(
        work: Dispatch,
        result: JsonObject,
        evidence: DurableTransaction.() -> Unit = {},
    ): Checkpoint = store.commit(lease) {
        val current = owned(work)
        val next = plan.phases.getOrNull(plan.phases.indexOfFirst { it.key == current.phase } + 1)
        evidence()
        save(enter(current.copy(results = current.results + (current.phase to result)), next))
    }

    /** An absent or ambiguous receipt never becomes permission to issue the write again. */
    suspend fun unknown(work: Dispatch): Checkpoint = store.commit(lease) {
        save(owned(work).copy(status = RunStatus.UNKNOWN))
    }

    suspend fun fail(work: Dispatch): Checkpoint = store.commit(lease) {
        save(owned(work).copy(status = RunStatus.FAILED))
    }

    suspend fun decide(key: String, decision: Decision): Delivery = store.commit(lease) {
        val current = load()
        current.decisions[key]?.let {
            require(it == decision) { "Conflicting decision for the same approval" }
            return@commit Delivery.DUPLICATE
        }
        if (current.status != RunStatus.WAITING || current.phase != key || expireIfDue(current)) {
            return@commit Delivery.CLOSED
        }
        val decided = current.copy(decisions = current.decisions + (key to decision), untilMillis = null)
        val next = plan.phases.getOrNull(plan.phases.indexOfFirst { it.key == key } + 1)
        save(if (decision.approved) enter(decided, next) else decided.copy(status = RunStatus.DENIED))
        Delivery.ACCEPTED
    }

    suspend fun cancel(): Checkpoint = store.commit(lease) {
        val current = load()
        if (current.status.terminal) return@commit current
        val step = plan.phases.single { it.key == current.phase } as? Phase.Step
        val uncertain = current.status in setOf(RunStatus.RUNNING, RunStatus.VERIFYING) &&
            step?.replay == ReplayPolicy.AT_MOST_ONCE
        save(current.copy(status = if (uncertain) RunStatus.UNKNOWN else RunStatus.CANCELLED, untilMillis = null))
    }

    /** Keep an interrupted write uncertain instead of reporting a clean cancel. */
    suspend fun abandonUnknown(): Checkpoint = store.commit(lease) {
        val current = load()
        if (current.status.terminal) return@commit current
        val step = plan.phases.single { it.key == current.phase } as? Phase.Step
        val uncertain = current.status in setOf(RunStatus.RUNNING, RunStatus.VERIFYING) &&
            step?.replay == ReplayPolicy.AT_MOST_ONCE
        save(current.copy(status = if (uncertain) RunStatus.UNKNOWN else RunStatus.CANCELLED, untilMillis = null))
    }

    private fun DurableTransaction.enter(state: Checkpoint, next: Phase?): Checkpoint {
        if (next == null) return state.copy(status = RunStatus.COMPLETED, untilMillis = null)
        val timeout = (next as? Phase.Approval)?.timeoutMillis
        val due = timeout?.let { duration ->
            val now = nowMillis?.invoke() ?: timestampMillis
            require(now <= Long.MAX_VALUE - duration)
            now + duration
        }
        return state.copy(
            phase = next.key, status = if (due == null) RunStatus.READY else RunStatus.WAITING,
            generation = 0, attempt = 0, untilMillis = due,
        )
    }

    private fun DurableTransaction.expireIfDue(current: Checkpoint): Boolean {
        if ((nowMillis?.invoke() ?: timestampMillis) < checkNotNull(current.untilMillis)) return false
        save(current.copy(status = RunStatus.TIMED_OUT))
        return true
    }

    private fun DurableTransaction.owned(work: Dispatch): Checkpoint = load().also {
        check(work.ref == ref && it == work.state && it.generation == lease.token.value)
        check(it.status == if (work is Dispatch.Verify) RunStatus.VERIFYING else RunStatus.RUNNING)
    }

    private fun DurableTransaction.load() = decode(checkNotNull(document(ref)) { "Unknown workflow" })

    private fun decode(value: JsonObject) = codec.decodeFromJsonElement<Checkpoint>(value).also { state ->
        require(state.schema == 1 && state.plan == plan) { "Workflow definition changed. Migrate or use the original version." }
        val index = plan.phases.indexOfFirst { it.key == state.phase }
        require(index >= 0)
        val phase = plan.phases[index]
        val done = state.status == RunStatus.COMPLETED
        val denied = state.status == RunStatus.DENIED
        require(!done || index == plan.phases.lastIndex)
        // A checkpoint must prove the whole prefix, including the approvals before a write.
        val prefix = plan.phases.take(index + if (done || denied) 1 else 0)
        require(state.results.keys == prefix.filterIsInstance<Phase.Step>().map { it.key }.toSet())
        require(state.decisions.keys == prefix.filterIsInstance<Phase.Approval>().map { it.key }.toSet())
        require(state.decisions.all { (key, decision) -> decision.approved == !(denied && key == state.phase) })
        val timed = state.status == RunStatus.WAITING || state.status == RunStatus.TIMED_OUT
        require(timed == (state.untilMillis != null))
        when (phase) {
            is Phase.Approval -> {
                require(timed || done || denied || state.status == RunStatus.CANCELLED)
                require(state.attempt == 0 && state.generation == 0L)
            }
            is Phase.Step -> {
                require(!timed && !denied)
                val unclaimed = state.status == RunStatus.READY ||
                    (state.status == RunStatus.CANCELLED && state.attempt == 0)
                if (unclaimed) require(state.attempt == 0 && state.generation == 0L)
                else require(state.attempt in 1..phase.maxAttempts && state.generation > 0)
                if (state.status == RunStatus.VERIFYING) {
                    require(phase.replay == ReplayPolicy.AT_MOST_ONCE || state.attempt == phase.maxAttempts)
                }
            }
        }
    }

    private fun DurableTransaction.save(state: Checkpoint): Checkpoint {
        putDocument(ref, codec.encodeToJsonElement(state).jsonObject)
        onTransition(state)
        return state
    }

    companion object {
        const val KIND = "workflow-v1"
        private val codec = Json { encodeDefaults = true }
    }
}
