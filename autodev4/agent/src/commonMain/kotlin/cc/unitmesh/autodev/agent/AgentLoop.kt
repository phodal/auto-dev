package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Some stream sources own resources until the consumer acknowledges the final message. */
internal fun interface ScopedModelStream : ModelStream {
    suspend fun consume(
        request: ModelRequest,
        emit: suspend (AssistantFrame) -> Unit,
        finish: suspend (Message) -> Message,
    ): Message

    override suspend fun stream(request: ModelRequest, emit: suspend (AssistantFrame) -> Unit): Message =
        consume(request, emit) { it }
}

/** A stateless run. The caller owns history and receives only messages added by this run. */
suspend fun runAgentLoop(
    prompts: List<Message>,
    context: AgentContext,
    config: LoopConfig,
    signal: AbortSignal = AbortSignal(),
    emit: EventSink = {}
): List<Message> = Loop(context, config, signal, emit).run(prompts)

internal fun checkContinuation(messages: List<Message>) {
    require(messages.isNotEmpty()) { "Cannot continue: no messages in context" }
    require(messages.last().role != "assistant") { "Cannot continue from message role: assistant" }
}

suspend fun runAgentLoopContinue(
    context: AgentContext,
    config: LoopConfig,
    signal: AbortSignal = AbortSignal(),
    emit: EventSink = {}
): List<Message> {
    checkContinuation(context.messages)
    return Loop(context, config, signal, emit).run(null)
}

private class Loop(
    initial: AgentContext,
    private val config: LoopConfig,
    private val signal: AbortSignal,
    private val emit: EventSink
) {
    private var context = initial.copy(messages = initial.messages.toList(), tools = initial.tools.toList())
    private var model = config.model
    private var level = config.thinkingLevel
    private val added = mutableListOf<Message>()

    private fun apply(update: TurnUpdate?) {
        if (update == null) return
        context = update.context ?: context
        model = update.model ?: model
        level = update.thinkingLevel ?: level
    }

    private fun append(messages: List<Message>) {
        if (messages.isEmpty()) return
        added.addAll(messages)
        context = context.copy(messages = context.messages + messages)
    }

    private suspend fun input(pending: List<Message>) {
        val declared = Transcript.declare(context.messages, pending, context.tools.map { it.declaration })
        val committed = declared.map { message ->
            emit(AgentEvent.MessageStart(message))
            val final = config.finalizeMessage(message)
            emit(AgentEvent.MessageEnd(final))
            final
        }
        append(committed)
    }

    suspend fun run(prompts: List<Message>?): List<Message> {
        emit(AgentEvent.AgentStart)
        emit(AgentEvent.TurnStart)
        if (prompts != null) input(prompts)
        var pending = config.steering()
        var previous: Turn? = null
        while (true) {
            val prepared = previous?.let { turn ->
                val update = config.prepareNextTurn(turn, signal)
                apply(update)
                // Capture steering that arrived during preparation without draining twice.
                if (pending.isEmpty()) pending = config.steering()
                emit(AgentEvent.TurnStart)
                update?.messages
            }.orEmpty()
            input(prepared + pending)
            apply(config.prepareRequest(context, model, level, signal))

            val message = request(initial = previous == null)
            append(listOf(message))
            val failed = message.stopReason == StopReason.ERROR || message.stopReason == StopReason.ABORTED
            val batch = if (failed) ToolBatch(emptyList(), false) else executeBatch(context, message, config, signal, emit)
            append(batch.messages)
            previous = Turn(message, batch.messages, context, added.toList())
            val action = config.finishTurn(previous, signal)
            emit(AgentEvent.TurnEnd(message, batch.messages))
            if (failed || action == TurnAction.END) break

            pending = config.steering()
            if ((batch.messages.isNotEmpty() && !batch.terminate) || pending.isNotEmpty()) continue
            pending = config.followUp()
            if (pending.isEmpty() && action != TurnAction.CONTINUE) break
        }
        val result = added.toList()
        emit(AgentEvent.AgentEnd(result))
        return result
    }

    private suspend fun request(initial: Boolean): Message {
        // A cancelled preflight never starts inference. Once admitted, queued turns go through
        // the stream with the same signal so the provider can settle outstanding input.
        if (initial && signal.aborted && !config.forwardInitialAbort) {
            val stopped = Message.assistant(model, emptyList(), StopReason.ABORTED, error = "Request aborted")
            emit(AgentEvent.MessageStart(stopped))
            emit(AgentEvent.MessageEnd(stopped))
            return stopped
        }
        val transformed = config.transformContext(context.messages, signal)
        val messages = config.convertToLlm(transformed)
        val request = ModelRequest(model, messages, signal, level, config.sessionId, config.options)
        var started = false
        suspend fun receive(frame: AssistantFrame) {
            when (frame.type) {
                "start" -> {
                    started = true
                    emit(AgentEvent.MessageStart(frame.partial))
                }
                "text_start", "text_delta", "text_end",
                "thinking_start", "thinking_delta", "thinking_end",
                "toolcall_start", "toolcall_delta", "toolcall_end" ->
                    if (started) emit(AgentEvent.MessageUpdate(frame))
            }
        }
        suspend fun finish(answer: Message): Message {
            val message = if (answer.fields.string("thinkingLevel") == level) answer
                else Message(JsonObject(answer.fields + ("thinkingLevel" to JsonPrimitive(level))))
            if (!started) emit(AgentEvent.MessageStart(message))
            val final = config.finalizeMessage(message)
            emit(AgentEvent.MessageEnd(final))
            return final
        }
        val stream = config.stream
        return if (stream is ScopedModelStream) stream.consume(request, ::receive, ::finish)
            else finish(stream.stream(request, ::receive))
    }
}
