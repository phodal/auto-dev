package cc.unitmesh.autodev.coding.nested

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.agent.runToolCall as runAgentToolCall
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.usage.combineUsage
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

interface NestedToolCallHost {
    fun isSequential(name: String): Boolean
    suspend fun runToolCall(call: ToolCall, parentToolCallId: String, signal: AbortSignal, update: ToolUpdate): ToolOutcome
    suspend fun emit(parentToolCallId: String, event: AgentEvent)
}

/** Callable tools may differ from those exposed to the model in the current context. */
class AgentNestedToolCallHost(
    private val context: () -> AgentContext,
    private val getTools: (() -> List<AgentTool>)? = null,
    private val sequential: () -> Boolean = { false },
    private val hooks: (parentToolCallId: String) -> ToolHooks = { ToolHooks() },
    private val onEvent: suspend (parentToolCallId: String, event: AgentEvent) -> Unit = { _, _ -> }
) : NestedToolCallHost {
    override fun isSequential(name: String) = sequential() ||
        (getTools?.invoke() ?: context().tools).firstOrNull { it.name == name }?.executionMode == ExecutionMode.SEQUENTIAL

    override suspend fun runToolCall(
        call: ToolCall, parentToolCallId: String, signal: AbortSignal, update: ToolUpdate
    ): ToolOutcome {
        val current = context()
        val assistant = current.messages.lastOrNull { it.role == "assistant" }
            ?: return ToolOutcome(call, ToolResult.text("No assistant message issued this call"), isError = true)
        val tools = getTools?.invoke() ?: current.tools
        return runAgentToolCall(call, assistant, current, tools, hooks(parentToolCallId), signal, update)
    }

    override suspend fun emit(parentToolCallId: String, event: AgentEvent) = onEvent(parentToolCallId, event)
}

class NestedToolCallRunner(
    private val host: NestedToolCallHost,
    private val reserved: (String) -> Boolean = { false }
) {
    private class Scope(val queue: Mutex, val recorder: NestedCallRecorder = NestedCallRecorder()) {
        val nextId = MutableStateFlow(1)
    }

    private val scopes = MutableStateFlow(emptyMap<String, Scope>())
    private val queue = Mutex()

    suspend fun execute(
        callerId: String,
        name: String,
        args: JsonElement = JsonObject(emptyMap()),
        signal: AbortSignal = AbortSignal(),
        onUpdate: ToolUpdate = {}
    ): ToolOutcome {
        val scope = scopes.updateAndGet { if (callerId in it) it else it + (callerId to Scope(queue)) }.getValue(callerId)
        var id: String
        do {
            id = "$callerId/${scope.nextId.getAndUpdate { it + 1 }}"
        } while (reserved(id))
        val call = ToolCall(buildJsonObject {
            put("type", "toolCall")
            put("id", id)
            put("name", name)
            put("arguments", if (args == JsonNull) JsonObject(emptyMap()) else args)
        })
        val record = scope.recorder.start(call)
        host.emit(callerId, AgentEvent.ToolStart(call))

        // Parallel branches share the nearest queue. A sequential parent holds its slot
        // while a fresh queue serializes its children without locking the parent twice.
        val exclusive = host.isSequential(name)
        suspend fun run(): ToolOutcome = try {
            val child = Scope(if (exclusive) Mutex() else scope.queue, scope.recorder)
            scopes.update { it + (id to child) }
            host.runToolCall(call, callerId, signal) { partial ->
                onUpdate(partial)
                host.emit(callerId, AgentEvent.ToolUpdate(call, partial))
            }
        } finally {
            scopes.update { it - id }
        }
        val outcome = if (exclusive) scope.queue.inTurn(signal, ::run)
            ?: ToolOutcome(call, ToolResult.text("Operation aborted"), isError = true)
        else run()

        val error = if (!outcome.isError) "" else outcome.result.fields.objects("content")
            .filter { it.string("type") == "text" }.joinToString("\n") { it.string("text").orEmpty() }
        scope.recorder.finish(record, outcome.isError, error)
        (outcome.result.fields["usage"] as? JsonObject)?.let(scope.recorder::addUsage)
        host.emit(callerId, AgentEvent.ToolEnd(outcome))
        return outcome
    }

    fun takeRecord(toolCallId: String): NestedCallSummary? {
        val recorder = scopes.getAndUpdate { it - toolCallId }[toolCallId]?.recorder ?: return null
        return NestedCallSummary(recorder.snapshot(), recorder.totalUsage)
    }

    internal fun attach(message: Message): Message {
        if (message.role != "toolResult") return message
        val id = message.fields.string("toolCallId") ?: return message
        val record = takeRecord(id) ?: return message
        val fields = message.fields.toMutableMap()
        record.calls?.let { fields["nestedCalls"] = it }
        record.usage?.let { fields["usage"] = combineUsage(fields["usage"] as? JsonObject, it) }
        return Message(JsonObject(fields))
    }

    fun clear() {
        scopes.value = emptyMap()
    }
}

private suspend fun Mutex.inTurn(signal: AbortSignal, run: suspend () -> ToolOutcome): ToolOutcome? {
    if (signal.aborted) return null
    val owner = Any()
    try {
        if (!tryLock(owner)) coroutineScope {
            val waiter = launch(start = CoroutineStart.UNDISPATCHED) { lock(owner) }
            val watcher = launch {
                // Native hosts may expose only a flag. Explicit abort() wakes us immediately.
                while (waiter.isActive && !signal.aborted) {
                    withTimeoutOrNull(50) { signal.awaitAbort() }
                }
                if (signal.aborted) waiter.cancel()
            }
            try {
                waiter.join()
            } finally {
                watcher.cancel()
            }
        }
        return if (holdsLock(owner) && !signal.aborted) run() else null
    } finally {
        // Cancellation can race with a successful lock and the return from coroutineScope.
        if (holdsLock(owner)) unlock(owner)
    }
}
