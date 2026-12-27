package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.schema.validateToolArguments
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import kotlin.time.TimeSource

private sealed interface Preparation {
    data class Ready(val tool: AgentTool, val input: ToolInput) : Preparation
    data class Rejected(val outcome: ToolOutcome) : Preparation
}

private fun failed(call: ToolCall, message: String, terminate: Boolean = false): ToolOutcome {
    val result = ToolResult.text(message)
    return ToolOutcome(
        call,
        if (terminate) ToolResult(JsonObject(result.fields + ("terminate" to JsonPrimitive(true)))) else result,
        isError = true
    )
}

internal fun Throwable.userMessage(): String {
    if (this is CancellationException || this is ListenerFailure) throw this
    return message ?: toString()
}

private suspend fun prepare(
    context: AgentContext,
    tools: List<AgentTool>,
    assistant: Message,
    call: ToolCall,
    hooks: ToolHooks,
    signal: AbortSignal
): Preparation {
    fun reject(error: String, terminate: Boolean = false) = Preparation.Rejected(failed(call, error, terminate))
    if (signal.aborted) return reject("Operation aborted")
    val tool = tools.find { it.name == call.name }
        ?: return reject(hooks.missing(call) ?: "Tool ${call.name} not found")
    return try {
        val raw = tool.prepareArguments(call.arguments)
        call.fields.string("argumentsError")?.takeIf { it.isNotEmpty() }?.let {
            return reject("Invalid arguments for tool \"${call.name}\": $it")
        }
        val args = validateToolArguments(tool.name, tool.declaration.parameters, raw)
        val input = ToolInput(context, assistant, call, args, signal)
        val decision = hooks.before(input)
        when {
            signal.aborted -> reject("Operation aborted")
            decision?.block == true -> reject(
                decision.reason?.takeIf { it.isNotEmpty() } ?: "Tool execution was blocked",
                decision.terminate
            )
            else -> Preparation.Ready(tool, input.copy(arguments = decision?.arguments ?: args))
        }
    } catch (e: Exception) {
        reject(e.userMessage())
    }
}

private fun ToolOutcome.applyOverride(changes: JsonObject): ToolOutcome {
    val fields = result.fields.toMutableMap()
    // A replacement presentation invalidates the previous machine-readable payload.
    if (changes["content"] != null && changes["content"] != JsonNull) fields.remove("structuredContent")
    for (key in listOf("content", "details", "usage", "terminate", "structuredContent")) {
        changes[key]?.takeUnless { it == JsonNull }?.let { fields[key] = it }
    }
    val error = (changes["isError"] as? JsonPrimitive)?.booleanOrNull ?: isError
    return copy(result = ToolResult(JsonObject(fields)), isError = error)
}

private suspend fun execute(ready: Preparation.Ready, hooks: ToolHooks, update: ToolUpdate): ToolOutcome {
    val (tool, input) = ready
    val call = input.call
    if (input.signal.aborted) return failed(call, "Operation aborted")
    val accepting = MutableStateFlow(true)
    val started = TimeSource.Monotonic.markNow()
    val result = try {
        ToolOutcome(call, tool.execute(call.id, input.arguments, input.signal) {
            if (accepting.value) update(it)
        })
    } catch (e: Exception) {
        failed(call, e.userMessage())
    } finally {
        accepting.value = false
    }
    val measured = result.copy(durationMs = started.elapsedNow().inWholeMilliseconds)
    return try {
        hooks.after(input, measured)?.let { measured.applyOverride(it) } ?: measured
    } catch (e: Exception) {
        failed(call, e.userMessage()).copy(durationMs = measured.durationMs)
    }
}

/** Nested calls and top-level calls share the same validation and hook pipeline. */
suspend fun runToolCall(
    call: ToolCall,
    assistant: Message,
    context: AgentContext,
    tools: List<AgentTool> = context.tools,
    hooks: ToolHooks = ToolHooks(),
    signal: AbortSignal = AbortSignal(),
    update: ToolUpdate = {}
): ToolOutcome = when (val pending = prepare(context, tools, assistant, call, hooks, signal)) {
    is Preparation.Rejected -> pending.outcome
    is Preparation.Ready -> execute(pending, hooks, update)
}

internal data class ToolBatch(val messages: List<Message>, val terminate: Boolean)

internal suspend fun executeBatch(
    context: AgentContext,
    assistant: Message,
    config: LoopConfig,
    signal: AbortSignal,
    emit: EventSink
): ToolBatch {
    val calls = assistant.calls
    if (calls.isEmpty()) return ToolBatch(emptyList(), false)
    val truncated = assistant.stopReason == StopReason.LENGTH
    val serial = truncated || config.toolExecution == ExecutionMode.SEQUENTIAL || calls.any { call ->
        context.tools.firstOrNull { it.name == call.name }?.executionMode == ExecutionMode.SEQUENTIAL
    }
    suspend fun start(call: ToolCall): Preparation {
        emit(AgentEvent.ToolStart(call))
        if (truncated) {
            return Preparation.Rejected(failed(
                call,
                "Tool call \"${call.name}\" was not executed: the response hit the output token limit, " +
                    "so its arguments may be truncated. Re-issue the tool call with complete arguments."
            ))
        }
        return prepare(context, context.tools, assistant, call, config.hooks, signal)
    }
    suspend fun finish(pending: Preparation): ToolOutcome {
        val outcome = when (pending) {
            is Preparation.Rejected -> pending.outcome
            is Preparation.Ready -> execute(pending, config.hooks) { emit(AgentEvent.ToolUpdate(pending.input.call, it)) }
        }
        emit(AgentEvent.ToolEnd(outcome))
        return outcome
    }
    val messages = mutableListOf<Message>()
    suspend fun record(outcome: ToolOutcome) {
        val message = outcome.message()
        emit(AgentEvent.MessageStart(message))
        val final = config.finalizeMessage(message)
        emit(AgentEvent.MessageEnd(final))
        messages.add(final)
    }
    val results = if (serial) {
        calls.map { call -> finish(start(call)).also { record(it) } }
    } else {
        // Prepare in source order before launching any operation, including approval hooks.
        val prepared = calls.map { call -> start(call).also { if (it is Preparation.Rejected) finish(it) } }
        val ordered = coroutineScope {
            prepared.map {
                when (it) {
                    is Preparation.Rejected -> CompletableDeferred(it.outcome)
                    is Preparation.Ready -> async { finish(it) }
                }
            }.awaitAll()
        }
        for (outcome in ordered) record(outcome)
        ordered
    }
    return ToolBatch(messages, results.all { it.result.terminate })
}
