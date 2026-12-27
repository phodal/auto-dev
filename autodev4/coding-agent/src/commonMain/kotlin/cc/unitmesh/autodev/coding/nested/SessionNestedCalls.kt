package cc.unitmesh.autodev.coding.nested

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal const val NESTED_TOOL_DEPTH_LIMIT = 8

private class NestedContext(val scope: NestedToolScope?, val depth: Int) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<NestedContext>
}

/** A native tool can call another session tool only from its own live invocation. */
class NestedToolScope internal constructor(
    val callId: String,
    val signal: AbortSignal,
    private val runner: NestedToolCallRunner
) {
    private val active = MutableStateFlow(true)
    internal fun expire() { active.value = false }

    internal suspend fun checkCurrent(): Int {
        val context = currentCoroutineContext()[NestedContext]
        check(active.value && context?.scope === this) { "The parent tool call is no longer active" }
        return context.depth
    }

    suspend fun executeTool(
        name: String, args: JsonElement = JsonObject(emptyMap()), update: ToolUpdate = {}
    ): ToolOutcome {
        val depth = checkCurrent()
        currentCoroutineContext().ensureActive()
        // Observers and approval callbacks must not inherit their caller's tool capability.
        return withContext(NestedContext(null, depth + 1)) {
            runner.execute(callId, name, args, signal, update)
        }
    }
}

suspend fun currentNestedToolScope(): NestedToolScope {
    val scope = currentCoroutineContext()[NestedContext]?.scope
        ?: error("Nested tool calls are not available in this context")
    scope.checkCurrent()
    return scope
}

/** Do not lend a tool capability to authorization, storage or other host callbacks. */
suspend fun <T> withoutNestedToolScope(block: suspend () -> T): T {
    val context = currentCoroutineContext()[NestedContext]
    if (context?.scope == null) return block()
    return withContext(NestedContext(null, context.depth)) { block() }
}

internal class SessionNestedCalls(
    context: () -> AgentContext,
    config: () -> LoopConfig,
    emit: suspend (String, AgentEvent) -> Unit
) {
    private val runner = NestedToolCallRunner(
        AgentNestedToolCallHost(
            context = context,
            sequential = { config().toolExecution == ExecutionMode.SEQUENTIAL },
            hooks = { parent -> bind(config().hooks, parent) },
            onEvent = emit
        ),
        // Model ids are opaque and can themselves contain slashes.
        reserved = { id -> context().messages.lastOrNull { it.role == "assistant" }?.calls?.any { it.id == id } == true }
    )

    fun bind(hooks: ToolHooks, parent: String? = null): ToolHooks {
        fun ToolInput.link() = if (parent == null) this else copy(parentToolCallId = parent)
        return hooks.copy(
            before = { input ->
                if (parent != null && (currentCoroutineContext()[NestedContext]?.depth ?: 0) > NESTED_TOOL_DEPTH_LIMIT) {
                    BeforeTool(block = true, reason = "Nested tool call depth exceeded")
                } else hooks.before(input.link())
            },
            after = { input, outcome -> hooks.after(input.link(), outcome) },
            aroundExecution = { input, execute ->
                val depth = if (parent == null) 0 else checkNotNull(currentCoroutineContext()[NestedContext]).depth
                hooks.aroundExecution(input.link()) {
                    val scope = NestedToolScope(input.call.id, input.signal, runner)
                    try {
                        withContext(NestedContext(scope, depth)) { execute() }
                    } finally {
                        scope.expire()
                    }
                }
            }
        )
    }

    fun attach(message: Message) = runner.attach(message)
    fun clear() = runner.clear()
}
