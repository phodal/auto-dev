package cc.unitmesh.autodev.host.delegation

import kotlinx.serialization.Serializable

/** Supplied by the authenticated host, never decoded from model arguments. */
@Serializable
data class Origin(val principal: String, val workspace: String, val source: String) {
    init { require(listOf(principal, workspace, source).none { it.isBlank() }) }
}

enum class Action { SUBMIT, OBSERVE, RESULT, CANCEL, OPEN, SEND }

/** Rotate revision on any change of account, native project, machine, model or policy. */
@Serializable
data class BindingRef(val instance: String, val target: String, val revision: String) {
    init { require(listOf(instance, target, revision).none { it.isBlank() }) }
}

data class Grant(val binding: BindingRef, val actions: Set<Action>)

fun interface AgentAccess {
    suspend fun grants(origin: Origin): List<Grant>
}

@Serializable
data class ExecutionRef(val id: String, val conversation: ConversationRef? = null) {
    internal val sessionId get() = conversation?.id ?: id
    init { require(id.matches(Regex("ext-[a-f0-9]{64}"))) }
}

@Serializable
enum class State {
    QUEUED, UNCONFIRMED, ACCEPTED, RUNNING, WAITING_FOR_USER, COMPLETED, FAILED, CANCELLED;
    val terminal get() = this == COMPLETED || this == FAILED || this == CANCELLED
}

@Serializable
enum class Cancellation { NONE, PENDING, CONFIRMED, REJECTED }

@Serializable
data class Execution(
    val ref: ExecutionRef,
    val state: State,
    val cancellation: Cancellation = Cancellation.NONE,
    val answer: String? = null,
)

/** Native identifiers stay behind the host execution reference. */
@Serializable
data class NativeRun(val target: String, val run: String, val thread: String? = null) {
    init { require(target.isNotBlank() && run.isNotBlank() && (thread == null || thread.isNotBlank())) }
}

data class Observation(val native: NativeRun, val state: State) {
    init { require(state != State.QUEUED) }
}
data class Answer(val native: NativeRun, val text: String) {
    init { require(text.isNotBlank()) }
}

/** A provider instance owns one configured target. Discovery exposes only authorized instances. */
interface AgentEndpoint {
    val binding: BindingRef
    suspend fun observe(native: NativeRun): Observation
}

interface AgentProvider : AgentEndpoint {
    suspend fun submit(key: ExecutionRef, prompt: String): Observation
}

interface ResultReader {
    suspend fun result(native: NativeRun): Answer?
}

/** Run the host guard once after any remote preflight, immediately before sending the interrupt. */
interface ExactCancellation {
    suspend fun cancel(native: NativeRun, beforeInterrupt: suspend () -> Unit): Observation
}

/** A miss never permits a second submission. */
interface SubmissionLookup {
    suspend fun lookup(key: ExecutionRef): Observation?
}

class AccessDenied : IllegalStateException("External agent unavailable or not authorized")
class InvalidReceipt : IllegalStateException("External execution receipt mismatch")

class AgentProviderRegistry(providers: List<AgentEndpoint>, private val access: AgentAccess) {
    private val instances = providers.associateBy { it.binding }
    init { require(instances.size == providers.size) }

    suspend fun discover(origin: Origin): List<Grant> {
        val grants = access.grants(origin)
        if (grants.distinctBy { it.binding }.size != grants.size) throw AccessDenied()
        return grants.mapNotNull { grant ->
            val provider = instances[grant.binding] ?: return@mapNotNull null
            val allowed = grant.actions.filterTo(mutableSetOf()) {
                when (it) {
                    Action.RESULT -> provider is ResultReader
                    Action.CANCEL -> provider is ExactCancellation
                    Action.SUBMIT -> provider is AgentProvider
                    Action.OPEN -> provider is ConversationProvider
                    Action.SEND -> provider is ConversationProvider && Action.OPEN in grant.actions
                    Action.OBSERVE -> true
                }
            }
            if (Action.OBSERVE !in allowed) null else Grant(grant.binding, allowed)
        }
    }

    internal suspend fun resolve(origin: Origin, binding: BindingRef, vararg actions: Action): AgentEndpoint {
        if (discover(origin).none { it.binding == binding && it.actions.containsAll(actions.toList()) }) throw AccessDenied()
        return instances.getValue(binding)
    }
}
