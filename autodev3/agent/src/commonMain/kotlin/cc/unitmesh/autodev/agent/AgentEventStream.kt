package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.ai.Message
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * A single run with one event queue. Collecting never starts another run, and result() can
 * be awaited independently of collection. For backpressure or result-only calls use runAgentLoop.
 */
class AgentEventStream internal constructor(
    scope: CoroutineScope,
    private val signal: AbortSignal,
    run: suspend (EventSink) -> List<Message>,
) {
    private val queue = Channel<AgentEvent>(Channel.UNLIMITED)
    private val completion = CompletableDeferred<List<Message>>()

    /** Like Pi's async iterator, multiple readers dequeue disjoint events. */
    val events: Flow<AgentEvent> = queue.receiveAsFlow()

    init {
        val producer = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                currentCoroutineContext().ensureActive()
                val messages = run { event ->
                    currentCoroutineContext().ensureActive()
                    queue.send(event)
                }
                completion.complete(messages)
            } catch (failure: Throwable) {
                completion.completeExceptionally(failure)
                queue.close(failure)
                if (failure is CancellationException) throw failure
            }
        }
        producer.invokeOnCompletion { cause ->
            if (cause != null) completion.completeExceptionally(cause)
            queue.close(cause)
        }
    }

    /** Request cooperative cancellation. The caller's scope owns hard cancellation. */
    fun abort() = signal.abort()
    suspend fun result(): List<Message> = completion.await()
}

fun CoroutineScope.agentLoop(
    prompts: List<Message>,
    context: AgentContext,
    config: LoopConfig,
    signal: AbortSignal = AbortSignal(),
) = AgentEventStream(this, signal) { emit -> runAgentLoop(prompts, context, config, signal, emit) }

fun CoroutineScope.agentLoopContinue(
    context: AgentContext,
    config: LoopConfig,
    signal: AbortSignal = AbortSignal(),
): AgentEventStream {
    checkContinuation(context.messages)
    return AgentEventStream(this, signal) { emit -> runAgentLoopContinue(context, config, signal, emit) }
}
