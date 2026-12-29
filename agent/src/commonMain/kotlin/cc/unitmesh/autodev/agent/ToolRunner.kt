package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.schema.undefinedValue
import cc.unitmesh.autodev.schema.validateToolArguments
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import kotlin.math.roundToLong
import kotlin.time.DurationUnit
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
        val raw = tool.prepareRaw(call.fields["arguments"] ?: undefinedValue())
        call.fields.string("argumentsError")?.takeIf { it.isNotEmpty() }?.let {
            return reject("Invalid arguments for tool \"${call.name}\": $it")
        }
        val args = validateToolArguments(tool.name, tool.declaration.parameters, raw, hooks.argumentDiagnostic)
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

/** Apply a presentation override without changing the call identity or its measured duration. */
fun ToolOutcome.applyOverride(changes: JsonObject): ToolOutcome {
    val fields = result.fields.toMutableMap()
    if (refused) {
        // Extra diagnostic details are safe, but the model must see the host's original refusal.
        changes["details"]?.let { fields["details"] = it }
        return copy(result = ToolResult(JsonObject(fields)), isError = true)
    }
    // A replacement presentation invalidates the previous machine-readable payload.
    if (changes["content"] != null && changes["content"] != JsonNull) fields.remove("structuredContent")
    for (key in listOf("content", "details", "usage", "terminate", "structuredContent")) {
        changes[key]?.takeUnless { it == JsonNull }?.let { fields[key] = it }
    }
    val error = (changes["isError"] as? JsonPrimitive)?.booleanOrNull ?: isError
    return copy(result = ToolResult(JsonObject(fields)), isError = error)
}

/** Materialize in-place host edits before applying its explicit result override. */
suspend fun ToolHooks.afterResult(input: ToolInput, outcome: ToolOutcome): ToolOutcome {
    val changes = after(input, outcome)
    val snapshot = snapshotResult(outcome.result)
    val current = if (snapshot === outcome.result) outcome else outcome.copy(result = snapshot)
    return changes?.let { current.applyOverride(it) } ?: current
}

private suspend fun execute(
    ready: Preparation.Ready,
    hooks: ToolHooks,
    batchStarted: Deferred<Unit>? = null,
    update: ToolUpdate
): ToolOutcome {
    val (tool, input) = ready
    val call = input.call
    currentCoroutineContext().ensureActive()
    if (input.signal.aborted) return failed(call, "Operation aborted")
    val measured = supervisorScope {
        val pending = mutableListOf<Deferred<Unit>>()
        val lock = Mutex()
        var accepting = true
        val started = TimeSource.Monotonic.markNow()
        val result = try {
            val send: ToolUpdate = { partial ->
                lock.withLock {
                    if (!accepting || !isActive) return@withLock
                    // An inline throw belongs to execute(). A suspended delivery settles separately.
                    val delivery = async(start = CoroutineStart.UNDISPATCHED) { update(partial) }
                    if (delivery.isCompleted) delivery.await() else pending += delivery
                }
            }
            ToolOutcome(call, hooks.aroundExecution(input) {
                tool.execute(call.id, input.arguments, input.signal, send)
            })
        } catch (e: Exception) {
            failed(call, e.userMessage()).copy(refused = e is ToolExecutionRefused)
        } finally {
            lock.withLock { accepting = false }
        }
        val duration = started.elapsedNow().toDouble(DurationUnit.MILLISECONDS).roundToLong()
        pending.awaitAll()
        result.copy(durationMs = duration)
    }
    batchStarted?.await()
    return try {
        hooks.afterResult(input, measured)
    } catch (e: Exception) {
        val message = e.userMessage()
        if (measured.refused) measured else failed(call, message).copy(durationMs = measured.durationMs)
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
    is Preparation.Ready -> execute(pending, hooks, update = update)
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
    suspend fun finish(pending: Preparation, batchStarted: Deferred<Unit>? = null): ToolOutcome {
        val outcome = when (pending) {
            is Preparation.Rejected -> pending.outcome
            is Preparation.Ready -> execute(pending, config.hooks, batchStarted) {
                emit(AgentEvent.ToolUpdate(pending.input.call, it))
            }
        }
        emit(AgentEvent.ToolEnd(outcome))
        return outcome
    }
    val messages = mutableListOf<Message>()
    suspend fun record(outcome: ToolOutcome) {
        val message = config.prepareToolResult(outcome.message())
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
            // Pi invokes the entire Promise.all map before a fast tool's after hook can abort its peers.
            val batchStarted = CompletableDeferred<Unit>()
            val running = prepared.map {
                when (it) {
                    is Preparation.Rejected -> CompletableDeferred(it.outcome)
                    is Preparation.Ready -> async(start = CoroutineStart.UNDISPATCHED) { finish(it, batchStarted) }
                }
            }
            batchStarted.complete(Unit)
            running.awaitAll()
        }
        for (outcome in ordered) record(outcome)
        ordered
    }
    return ToolBatch(messages, results.all { it.result.terminate })
}
