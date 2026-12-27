@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.AgentSession
import cc.unitmesh.autodev.coding.CompactionPolicy
import cc.unitmesh.autodev.coding.CompactionEvent
import cc.unitmesh.autodev.coding.NavigationOptions
import cc.unitmesh.autodev.coding.NavigationResult
import cc.unitmesh.autodev.coding.SessionHooks
import cc.unitmesh.autodev.coding.compaction.CompactionResult
import cc.unitmesh.autodev.coding.nested.AgentNestedToolCallHost
import cc.unitmesh.autodev.coding.nested.NestedToolCallRunner
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.coding.usage.combineUsage
import cc.unitmesh.autodev.host.plugins.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlin.uuid.Uuid

data class Attempt(val sessionId: String, val id: String)
data class RunResult(
    val attempt: Attempt, val messages: List<Message>, val aborted: Boolean,
    val pendingSteering: List<Message> = emptyList(), val pendingFollowUps: List<Message> = emptyList()
)

/** A host session has a fixed principal, target, model adapter, and set of registered capabilities. */
class ExecutionHost(
    val binding: ExecutionBinding,
    manager: SessionManager,
    model: Model,
    stream: ModelStream,
    private val registrations: List<Registration>,
    private val authorizer: Authorizer,
    val receipts: ReceiptStore = MemoryReceiptStore(),
    systemPrompt: String? = null,
    options: JsonObject = JsonObject(emptyMap()),
    thinkingLevel: String = "off",
    compaction: CompactionPolicy? = null,
    hooks: ToolHooks = ToolHooks(),
    systemSections: ((AgentState) -> JsonObject)? = null,
    retryPolicy: RetryPolicy? = null,
    sessionHooks: SessionHooks? = null,
    pluginGrants: List<PluginGrant> = emptyList(),
    nestedCalls: NestedToolCallRunner? = null
) {
    private class Active(sessionId: String, val acceptsMessages: Boolean = true) {
        val attempt = Attempt(sessionId, Uuid.generateV7().toString())
        val signal = AbortSignal()
        val done = CompletableDeferred<Unit>()
        var steering = emptyList<Message>()
        var followUps = emptyList<Message>()
    }

    private val control = Mutex()
    private val staging = Mutex()
    private var closed = false
    private var active: Active? = null
    private var replacement: Active? = null
    private val observed = MutableStateFlow<Attempt?>(null)
    val attempts = observed.asStateFlow()
    private val pluginError = MutableStateFlow<String?>(null)
    val lastPluginError = pluginError.asStateFlow()
    private val installed = MutableStateFlow(PluginSet())
    val plugins: List<PluginDescriptor> get() = installed.value.descriptors.toList()
    val commands: List<PluginCommandDescriptor> get() = installed.value.commandDescriptors.toList()
    private var pending: PluginSet? = null
    private val loader = PluginLoader(binding, pluginGrants, registrations.map { it.tool.name }.toSet()) {
        pluginError.value = it
    }
    private val registeredEffects = MutableStateFlow(registrations.associate { it.tool.name to it.effect })
    private val fixedTools = registrations.map { registration ->
        registration.bind(binding, authorizer, receipts) { checkNotNull(observed.value).id }
    }

    init {
        require(binding.sessionId == manager.sessionId && binding.workspace == manager.cwd) {
            "Session does not belong to the bound execution target"
        }
    }

    internal val toolHooks: ToolHooks =
        if (pluginGrants.none { it.interceptTools.isNotEmpty() }) hooks
        else hooks.withPlugins { installed.value.interceptors }

    private val session = AgentSession(
        manager,
        LoopConfig(
            model, stream, thinkingLevel, options = options,
            hooks = toolHooks,
            finishTurn = { _, signal -> if (signal.aborted) TurnAction.END else null },
            finalizeMessage = { message -> attachNestedCalls(message) }
        ),
        tools = fixedTools,
        systemPrompt = systemPrompt,
        compaction = compaction,
        hooks = sessionHooks,
        systemSections = systemSections,
        retryPolicy = retryPolicy
    )

    private val nested = nestedCalls ?: NestedToolCallRunner(AgentNestedToolCallHost(
        context = { AgentContext(session.state.messages, session.state.tools) },
        getTools = { session.state.tools }
    ))

    init {
        if (pluginGrants.isNotEmpty()) session.subscribe { event, signal ->
            // Plugin observers wait on the attempt signal so stop can release a hung delivery.
            // Host renderers stay on session.subscribe and still receive the same events.
            // Copy live observers first so a mid-round unsubscribe applies on the next dispatch.
            for (listener in installed.value.listeners.liveSnapshot()) signal.awaitObserver { listener(event) }
        }
    }

    val nestedCalls: NestedToolCallRunner get() = nested
    fun effectOf(name: String): Effect? = registeredEffects.value[name]

    /** Stage the complete graph in isolation. An active attempt keeps its original tools and subscriptions. */
    suspend fun reloadPlugins(plugins: List<HostPlugin>): PluginHandle =
        reloadSources(plugins.map(PluginSource::bundled))

    // Serialize imports without holding the prompt lock. A slow older load cannot replace a newer one.
    suspend fun reloadSources(sources: List<PluginSource>): PluginHandle {
        val plan = sources.toList()
        return staging.withLock { installSources(plan) }
    }

    private suspend fun installSources(sources: List<PluginSource>): PluginHandle {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        control.withLock { check(!closed) { "Session is closed" } }
        val candidate = loader.prepare(sources)
        val token = candidate.token
        val previous = try {
            control.withLock {
                caller.ensureActive()
                check(!closed) { "Session is closed" }
                schedule(candidate)
            }
        } catch (failure: Throwable) {
            candidate.dispose()
            throw failure
        }
        previous?.dispose()
        return PluginHandle {
            val retired = control.withLock {
                if (closed || (pending ?: installed.value).token !== token) return@PluginHandle false
                schedule(PluginSet())
            }
            retired?.dispose()
            true
        }
    }

    // Called under control. Staging a second candidate retires only the candidate it supersedes.
    private fun schedule(next: PluginSet): PluginSet? {
        if (active != null) return pending.also { pending = next }
        val token = next.token
        session.setTools(fixedTools + next.tools.map { registration ->
            registration.bind(binding, authorizer, receipts) {
                check(installed.value.token === token) { "Plugin no longer active" }
                checkNotNull(observed.value).id
            }
        })
        registeredEffects.value = (registrations.associate { it.tool.name to it.effect } +
            next.tools.associate { it.tool.name to it.effect })
        return installed.value.also { installed.value = next }
    }

    private fun attachNestedCalls(message: Message): Message {
        if (message.role != "toolResult") return message
        val id = message.fields.string("toolCallId") ?: return message
        val record = nested.takeRecord(id) ?: return message
        val fields = message.fields.toMutableMap()
        record.calls?.let { fields["nestedCalls"] = it }
        record.usage?.let { fields["usage"] = combineUsage(fields["usage"] as? JsonObject, it) }
        return Message(JsonObject(fields))
    }

    val state: AgentState get() = session.state
    val states get() = session.states
    val leafId get() = session.manager.leafId
    fun tree() = session.manager.getTree()
    fun stats() = session.stats()
    fun subscribe(listener: AgentListener) = session.subscribe(listener)
    fun subscribeRetry(listener: suspend (RetryEvent) -> Unit) = session.subscribeRetry(listener)
    fun subscribeCompaction(listener: suspend (CompactionEvent) -> Unit) = session.subscribeCompaction(listener)

    fun close() {
        check(control.tryLock()) { "Wait for the active operation before closing" }
        val retired = try {
            check(active == null && replacement == null) { "Stop the active attempt before closing" }
            if (closed) return
            val previous = installed.value
            if (previous.tools.isNotEmpty()) session.setTools(fixedTools)
            installed.value = PluginSet()
            closed = true
            session.dispose()
            previous
        } finally {
            control.unlock()
        }
        retired.dispose()
    }

    suspend fun prompt(text: String): RunResult = execute(Active(binding.sessionId), text)
    suspend fun resume(): RunResult = execute(Active(binding.sessionId), null)

    suspend fun navigateTree(entry: String, options: NavigationOptions = NavigationOptions()): NavigationResult =
        own(Active(binding.sessionId, acceptsMessages = false)) {
            session.navigateTree(entry, options, signal = it.signal)
        }

    suspend fun compact(instructions: String? = null): CompactionResult? =
        own(Active(binding.sessionId, acceptsMessages = false)) { session.compact(instructions, it.signal) }

    /** Invoke a granted plugin command from the host. Prompt text and model output never dispatch commands. */
    suspend fun invokeCommand(name: String, args: String = ""): String =
        own(Active(binding.sessionId, acceptsMessages = false)) { run ->
            requirePluginCommandName(name)
            val command = installed.value.commands.firstOrNull { it.descriptor.name == name }
            requireNotNull(command) { "Command not found: $name" }
            run.signal.awaitCallback {
                command.handler(PluginCommandCall(args, binding, run.attempt.id, run.signal))
            }
        }

    suspend fun stop(expected: Attempt): Boolean = control.withLock {
        val run = active ?: return@withLock false
        if (run.attempt != expected) return@withLock false
        run.signal.abort()
        true
    }

    suspend fun steer(expected: Attempt, text: String) = enqueue(expected, text, steer = true)
    suspend fun followUp(expected: Attempt, text: String) = enqueue(expected, text, steer = false)
    fun peekQueuedMessages() = session.peekQueuedMessages()

    private suspend fun enqueue(expected: Attempt, text: String, steer: Boolean): Boolean = control.withLock {
        val run = active ?: return@withLock false
        if (!run.acceptsMessages || expected != run.attempt || run.signal.aborted) return@withLock false
        if (steer) session.steer(Message.user(text)) else session.followUp(Message.user(text))
        true
    }

    /** Reserve the next slot before stopping the observed attempt. No intervening prompt may overtake it. */
    suspend fun sendNow(expected: Attempt, text: String, confirmed: Boolean): RunResult {
        require(confirmed) { "Replacing an active prompt requires confirmation" }
        val next = Active(binding.sessionId)
        val before = control.withLock {
            val current = checkNotNull(active) { "The observed attempt has already finished" }
            check(current.acceptsMessages) { "Wait for session maintenance to finish" }
            check(current.attempt == expected && replacement == null) { "Attempt changed" }
            replacement = next
            current.signal.abort()
            current
        }
        try {
            before.done.await()
            return execute(next, text)
        } finally {
            withContext(NonCancellable) {
                control.withLock { if (replacement === next) replacement = null }
            }
        }
    }

    private suspend fun execute(run: Active, text: String?): RunResult {
        val messages = own(run) {
            if (text == null) session.resume(it.signal) else session.prompt(text, it.signal)
        }
        return RunResult(run.attempt, messages, run.signal.aborted, run.steering, run.followUps)
    }

    private suspend fun <T> own(run: Active, block: suspend (Active) -> T): T {
        control.withLock {
            check(!closed) { "Session is closed" }
            check(active == null && (replacement == null || replacement === run)) { "A prompt is already active" }
            replacement = null
            active = run
            observed.value = run.attempt
        }
        try {
            return block(run)
        } finally {
            withContext(NonCancellable) {
                val retired = control.withLock {
                    // Never deliver accepted input to a different attempt after a stop or explicit end.
                    if (run.acceptsMessages) {
                        run.steering = session.steeringMessages()
                        run.followUps = session.followUpMessages()
                        session.clearAllQueues()
                    }
                    active = null
                    observed.value = null
                    nested.clear()
                    try {
                        pending?.let { pending = null; schedule(it) }
                    } finally {
                        run.done.complete(Unit)
                    }
                }
                retired?.dispose()
            }
        }
    }
}
