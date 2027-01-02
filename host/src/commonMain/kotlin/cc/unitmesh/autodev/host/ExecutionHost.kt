@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.catalog.clampThinkingLevel
import cc.unitmesh.autodev.ai.catalog.isModelType
import cc.unitmesh.autodev.coding.AgentSession
import cc.unitmesh.autodev.coding.CompactionPolicy
import cc.unitmesh.autodev.coding.CompactionEvent
import cc.unitmesh.autodev.coding.NavigationOptions
import cc.unitmesh.autodev.coding.NavigationResult
import cc.unitmesh.autodev.coding.BoundaryDecision
import cc.unitmesh.autodev.coding.SessionHooks
import cc.unitmesh.autodev.coding.nested.AgentNestedToolCallHost
import cc.unitmesh.autodev.coding.nested.NestedToolCallRunner
import cc.unitmesh.autodev.coding.usage.combineUsage
import cc.unitmesh.autodev.coding.compaction.CompactionResult
import cc.unitmesh.autodev.coding.compaction.CompactionSettings
import cc.unitmesh.autodev.coding.compaction.Summarizer
import cc.unitmesh.autodev.coding.compaction.modelSummarizer
import cc.unitmesh.autodev.coding.compaction.estimateTokens
import cc.unitmesh.autodev.coding.compaction.shouldCompact
import cc.unitmesh.autodev.coding.findLatestResponse
import cc.unitmesh.autodev.coding.isVirtualModel
import cc.unitmesh.autodev.coding.models.ModelKey
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.durable.ReplayPolicy
import cc.unitmesh.autodev.durable.TaskKind
import cc.unitmesh.autodev.durable.TaskRecord
import cc.unitmesh.autodev.durable.MemoKey
import cc.unitmesh.autodev.durable.DocumentRef
import cc.unitmesh.autodev.durable.DurableDocumentWrite
import cc.unitmesh.autodev.durable.TaskStatus
import cc.unitmesh.autodev.durable.replayPolicyFor
import cc.unitmesh.autodev.host.plugins.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.uuid.Uuid
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

private class DurableToolOwner(val taskId: String) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<DurableToolOwner>
}

internal fun durableModelTaskId(): String = "model-${Uuid.generateV7()}"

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
    stream: ModelStream?,
    private val registrations: List<Registration>,
    authorizer: Authorizer,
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
    modelTargets: List<HostModelTarget> = emptyList(),
    automaticCompaction: CompactionSettings? = null,
    private val durable: DurableRuntime? = null,
    private val executionEnv: ExecutionEnv? = null,
    nestedCalls: NestedToolCallRunner? = null,
) {
    private class Active(
        sessionId: String,
        val acceptsMessages: Boolean = true,
        val submission: DurableSubmission? = null,
        attemptId: String? = null,
    ) {
        val attempt = Attempt(sessionId, attemptId ?: Uuid.generateV7().toString())
        var returned: List<Message>? = null
        fun result(aborted: Boolean = signal.aborted) = RunResult(attempt, returned.orEmpty(), aborted, steering, followUps)
        val signal = AbortSignal()
        val done = CompletableDeferred<Unit>()
        var steering = emptyList<Message>()
        var followUps = emptyList<Message>()
        var approvedRoute: Pair<HostModelTarget, String>? = null
    }

    private val control = Mutex()
    private val submissions = Mutex()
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
    private var pendingBackgroundCompact: String? = null
    private var runningBackgroundCompactInstructions: String? = null
    private var backgroundCompactRequested = false
    private var closeScheduled = false
    private val compactSettings = automaticCompaction ?: compaction?.settings
    private val compactWindow = compaction?.contextWindow
    private val backgroundJobs = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var backgroundCompactJob: Deferred<CompactionResult?>? = null
    // A supervised retry resolves the current policy again, including for replayable reads.
    private val authorizer: Authorizer = if (durable?.supervisedRequest != null) authorizer
        else memoizingAuthorizer(authorizer, durable)
    private val memoizedHooks: SessionHooks? = memoizingHooks(sessionHooks, durable)
    private val activeReceipts: ReceiptStore =
        if (durable != null && receipts is MemoryReceiptStore) StoreReceipts(durable, binding) else receipts
    private val approvedTargets = freezeModelTargets(model, modelTargets)
    private val virtualKey = approvedTargets.takeIf { it.isNotEmpty() }?.let { ModelKey(model.provider, model.id) }
    private val targetKeys = approvedTargets.map { ModelKey(it.model.provider, it.model.id) }
    private val loader = PluginLoader(
        binding, pluginGrants, registrations.map { it.tool.name }.toSet(), virtualKey, pluginError
    )
    private val registeredEffects = MutableStateFlow(registrations.associate { it.tool.name to it.effect })
    private val fixedTools = registrations.map { registration ->
        persistTool(
            registration,
            registration.bind(binding, this.authorizer, activeReceipts) {
                if (durable != null) STABLE_OPERATION_ATTEMPT else checkNotNull(observed.value).id
            },
        )
    }

    init {
        require(compaction == null || automaticCompaction == null) { "Specify one compaction policy" }
        require(binding.sessionId == manager.sessionId && binding.workspace == manager.cwd) {
            "Session does not belong to the bound execution target"
        }
        require(executionEnv == null || executionEnv.target == binding.target) {
            "Execution environment does not match the bound target"
        }
    }

    private val innerStream = if (approvedTargets.isEmpty()) {
        requireNotNull(stream) { "A physical model requires a stream" }
    } else ModelStream { request, emit ->
        dispatchVirtual(model, request, emit)
    }
    private fun trackedStream(stream: ModelStream, purpose: String) = durable?.modelStream(
        stream, purpose, owner = { checkNotNull(observed.value).id }, leaf = { leafId },
    ) ?: stream
    private val routedStream = trackedStream(innerStream, "turn")
    internal val toolHooks: ToolHooks =
        if (pluginGrants.none { it.interceptTools.isNotEmpty() }) hooks
        else hooks.withPlugins { installed.value.interceptors }

    private val session: AgentSession = AgentSession(
        manager,
        LoopConfig(
            model, routedStream, thinkingLevel, options = options,
            hooks = toolHooks,
            prepareRequest = { context, _, _, signal ->
                prepareVirtual(context, signal)
            },
            finishTurn = { _, signal -> if (signal.aborted) TurnAction.END else null },
            prepareToolResult = { message -> attachNestedCalls(message) }
        ),
        tools = fixedTools,
        systemPrompt = systemPrompt,
        compaction = compaction ?: automaticCompaction?.let { settings ->
            CompactionPolicy(hostSummarizer(model, options), settings)
        },
        hooks = memoizedHooks,
        systemSections = systemSections,
        retryPolicy = retryPolicy,
        lookupModel = if (virtualKey == null) null else ::lookupApproved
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
            persistTool(
                registration,
                registration.bind(binding, this.authorizer, activeReceipts) {
                    check(installed.value.token === token) { "Plugin no longer active" }
                    if (durable != null) STABLE_OPERATION_ATTEMPT else checkNotNull(observed.value).id
                },
            )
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
    fun stats(): cc.unitmesh.autodev.coding.usage.SessionStats {
        session.manager.hydrate()
        return session.stats()
    }
    fun subscribe(listener: AgentListener) = session.subscribe(listener)
    fun subscribeRetry(listener: suspend (RetryEvent) -> Unit) = session.subscribeRetry(listener)
    fun subscribeCompaction(listener: suspend (CompactionEvent) -> Unit) = session.subscribeCompaction(listener)

    fun close() {
        val compactJob = backgroundCompactJob
        backgroundCompactJob = null
        if (compactJob != null) {
            if (control.tryLock()) {
                try {
                    active?.signal?.abort()
                } finally {
                    control.unlock()
                }
            }
            compactJob.cancel()
            joinJobBlocking(compactJob)
            if (!compactJob.isCompleted) {
                // JS and Wasm cannot block. Finish disposal after the cancelled compaction unwinds.
                closeScheduled = true
                compactJob.invokeOnCompletion { finishClose() }
                return
            }
        }
        finishClose()
    }

    private fun finishClose() {
        backgroundJobs.cancel()
        check(control.tryLock()) { "Wait for the active operation before closing" }
        val retired = try {
            check(active == null && replacement == null) { "Stop the active attempt before closing" }
            if (closed) return
            val previous = installed.value
            if (previous.tools.isNotEmpty()) session.setTools(fixedTools)
            installed.value = PluginSet()
            closed = true
            closeScheduled = false
            session.dispose()
            previous
        } finally {
            control.unlock()
        }
        retired.dispose()
    }

    suspend fun prompt(text: String, requestId: String? = null): RunResult {
        if (durable == null) return freshPrompt(text)
        return withSubmissionSlot {
            if (requestId == null) freshPrompt(text) else submit(durable, text, requestId)
        }
    }

    private suspend fun freshPrompt(text: String): RunResult {
        awaitBackgroundCompactionIfNeeded(estimateTokens(Message.user(text).fields))
        return execute(Active(binding.sessionId), text)
    }

    private suspend fun <T> withSubmissionSlot(block: suspend () -> T): T {
        if (!submissions.tryLock()) throw SubmissionConflict("A prompt is already active")
        try {
            return block()
        } finally {
            submissions.unlock()
        }
    }

    private suspend fun submit(runtime: DurableRuntime, text: String, requestId: String): RunResult {
        if (requestId.isBlank()) throw SubmissionConflict("Empty request id")
        val stored = runtime.store.findSubmission(binding.sessionId, requestId)
        if (stored != null) {
            if (stored.string("requestId") != requestId || stored.string("text") != text) {
                throw SubmissionConflict("Request id already bound to different input")
            }
            when (stored.string("status")) {
                "completed" -> return stored.submissionResult(binding.sessionId)
                "cancelled" -> return stored.submissionResult(binding.sessionId).also {
                    if (!it.aborted) throw SubmissionConflict("Original submission result is not cancelled")
                }
                "pending" -> Unit
                else -> throw SubmissionConflict("Interrupted submission requires reconciliation")
            }
        }
        awaitBackgroundCompactionIfNeeded(estimateTokens(Message.user(text).fields))
        val leaf = if (stored == null) session.manager.leafId else stored.string("leafId")
        val submission = DurableSubmission(requestId, text, leaf, stored)
        val previous = if (stored == null) emptyList() else submittedMessages(submission)
        val attemptId = stored?.string("attemptId")
        // A legacy pending marker at the unchanged leaf predates dispatch. Never invent an id for journaled work.
        if (stored != null && attemptId.isNullOrBlank() && (previous.isNotEmpty() || session.manager.leafId != leaf ||
                runtime.store.unfinishedTasks(binding.sessionId).isNotEmpty() || runtime.store.listReceipts(binding.sessionId).isNotEmpty())) {
            throw SubmissionConflict("Cannot identify the original attempt. Reconcile the session journal.")
        }
        val run = Active(binding.sessionId, submission = submission, attemptId = attemptId?.takeIf { it.isNotBlank() })
        if (stored == null) return execute(run, text)
        val task = runtime.store.lookupTask(binding.sessionId, run.attempt.id)
        if (task?.status?.terminal == true) throw SubmissionConflict("Original submission result unavailable")
        return when {
            previous.isEmpty() -> execute(run, text, recover = true)
            selectedTailNeedsResume() -> execute(run, null, recover = true, previous = previous)
            else -> execute(run, null, recover = true, previous = previous, settled = true)
        }
    }

    // Only the accepted branch can prove which input and results are already durable.
    private fun submittedMessages(submission: DurableSubmission): List<Message> {
        val branch = session.manager.getBranch()
        val start = if (submission.leaf == null) 0 else branch.indexOfFirst { it.string("id") == submission.leaf } + 1
        if (submission.leaf != null && start == 0) throw SubmissionConflict("Submitted branch is no longer selected")
        val messages = branch.drop(start).mapNotNull { (it["message"] as? JsonObject)?.let(::Message) }
        if (messages.isNotEmpty() && messages.filter { it.role == "user" }.singleOrNull()?.text != submission.text) {
            throw SubmissionConflict("Cannot identify the original submission in this branch")
        }
        return messages
    }

    private fun selectedTailNeedsResume(): Boolean {
        val history = sessionHistory()
        val last = history.lastOrNull() ?: return false
        if (last.role == "user" || last.role == "toolResult") return true
        if (last.role != "assistant") return false
        // A result preceding this assistant cannot answer a call in the current batch.
        return last.calls.isNotEmpty() || last.stopReason !in setOf(StopReason.STOP, StopReason.TOOL_USE)
    }

    suspend fun resume(): RunResult = withSubmissionSlot { checkNotNull(resumeSelected(onlyIfNeeded = false)) }

    /** Takeover is idempotent. Background work alone never authorizes a conversation continuation. */
    suspend fun resumeIfNeeded(): RunResult? = withSubmissionSlot { resumeSelected(onlyIfNeeded = true) }

    private suspend fun resumeSelected(onlyIfNeeded: Boolean): RunResult? {
        requireLocalSession()
        val pending = durable?.store?.readDocument(binding.sessionId, activeSubmission(binding.sessionId))
        if (pending != null) {
            val text = pending.string("text") ?: throw SubmissionConflict("Missing pending input")
            val id = pending.string("requestId") ?: throw SubmissionConflict("Missing pending request id")
            val runtime = checkNotNull(durable)
            if (pending.string("status") != "pending" || runtime.store.findSubmission(binding.sessionId, id) != pending) {
                throw SubmissionConflict("Pending submission does not match the accepted request")
            }
            return submit(runtime, text, id)
        }
        if (onlyIfNeeded && !selectedTailNeedsResume()) {
            durable?.reconcileCompletedModels()
            return null
        }
        awaitBackgroundCompactionIfNeeded()
        return execute(Active(binding.sessionId), null, recover = true)
    }

    /** Wait for a deferred background compaction. Tests use this before closing the host. */
    suspend fun awaitBackgroundCompaction() {
        backgroundCompactJob?.await()
        backgroundCompactJob = null
    }

    private fun sessionHistory() = session.manager.buildSessionContext().messages.map(::Message)

    // Intent arguments have already passed preparation, validation and host hooks.
    private suspend fun refuseUnknownOutcome(tool: String, args: JsonObject) {
        val runtime = durable ?: return
        if (runtime.supervisedRequest != null) {
            if (runtime.cancelRequested?.invoke() == true) {
                throw ToolExecutionRefused("Run cancelled")
            }
            if (runtime.store.hasBlockingUnconfirmedReceipt(binding.sessionId)) {
                throw ToolExecutionRefused("Reconcile the outstanding operation before writing again.")
            }
            return
        }
        if (runtime.store.listReceipts(binding.sessionId).any {
                it.result == null && it.intent.string("tool") == tool && it.intent["arguments"] == args
            }) {
            throw ToolExecutionRefused("Operation outcome unknown. Reconcile the previous $tool invocation before retrying.")
        }
    }

    private suspend fun recoverInterruptedTurn(signal: AbortSignal) {
        val runtime = durable ?: return
        val history = sessionHistory()
        val assistantIndex = history.indexOfLast { it.role == "assistant" }
        if (assistantIndex < 0) return
        val assistant = history[assistantIndex]
        val tail = history.drop(assistantIndex + 1)
        if (tail.any { it.role != "toolResult" }) return
        val answered = tail
            .filter { it.role == "toolResult" }
            .mapNotNull { it.fields.string("toolCallId") }
            .toSet()
        if (tail.isNotEmpty() && assistant.calls.all { it.id in answered }) return
        val receipts = runtime.store.listReceipts(binding.sessionId)
        for (call in assistant.calls) {
            if (call.id in answered) continue
            val sameCall = receipts.filter {
                it.callId == call.id && (runtime.supervisedRequest == null || it.attemptId == STABLE_OPERATION_ATTEMPT)
            }
            val registration = registrations.firstOrNull { it.tool.name == call.name }
            val prepared = registration?.tool?.prepareArguments?.invoke(call.arguments)
            val stored = sameCall.lastOrNull { receiptMatches(it, call, prepared) }
            val conflict = stored == null && sameCall.isNotEmpty()
            val bound = fixedTools.firstOrNull { it.name == call.name }
            val completedRead = if (registration?.effect == Effect.READ && !conflict && stored == null) {
                val task = runtime.store.lookupTask(binding.sessionId, call.id)
                if (task?.kind == TaskKind.TOOL_CALL && task.replay == ReplayPolicy.SAFE &&
                    task.ownerTaskId == observed.value?.id && task.status == TaskStatus.COMPLETED &&
                    task.checkpoint == prepared) {
                    runtime.store.readDocument(binding.sessionId, DocumentRef("tool-result", binding.sessionId, call.id))
                } else null
            } else null
            var replayFailed = false
            val result = when {
                conflict -> ToolResult.text("Operation receipt does not match the recovered tool call.")
                stored?.result != null -> ToolResult(stored.result!!)
                stored != null -> ToolResult.text("Operation outcome unknown. The previous invocation was interrupted.")
                completedRead != null -> ToolResult(completedRead)
                registration?.effect == Effect.READ && bound != null -> try {
                    bound.execute(call.id, call.arguments, signal) { }
                } catch (failure: Exception) {
                    // Service shutdown during replay must not journal a synthetic tool error.
                    currentCoroutineContext().ensureActive()
                    replayFailed = true
                    ToolResult.text(failure.message ?: "Read tool replay failed")
                }
                else -> ToolResult.text("Tool call was interrupted before a durable result was recorded.")
            }
            val replayedRead = !conflict && stored == null && registration?.effect == Effect.READ && bound != null
            session.manager.appendMessage(
                ToolOutcome(
                    call,
                    result,
                    isError = when {
                        stored?.result != null && !conflict -> result.isError
                        replayedRead -> replayFailed || result.isError
                        else -> true
                    },
                ).message().fields
            )
        }
        if (assistant.calls.isEmpty() && assistant.stopReason != StopReason.STOP && assistant.stopReason != StopReason.TOOL_USE) {
            session.followUp(Message.user("Continue the interrupted model request."))
        }
        runtime.store.commit(runtime.lease) {
            putTask(
                TaskRecord(
                    id = "recover-${assistant.fields.string("timestamp") ?: "turn"}",
                    sessionId = binding.sessionId,
                    kind = TaskKind.MODEL_REQUEST,
                    replay = ReplayPolicy.SAFE,
                    checkpoint = buildJsonObject { put("recovered", true) },
                    status = TaskStatus.COMPLETED,
                )
            )
        }
    }

    suspend fun navigateTree(entry: String, options: NavigationOptions = NavigationOptions()): NavigationResult =
        own(Active(binding.sessionId, acceptsMessages = false)) {
            hydrateWorkingSet()
            session.navigateTree(entry, options, signal = it.signal)
        }

    private suspend fun hydrateWorkingSet() {
        val runtime = durable ?: return
        runtime.store.load(binding.sessionId)?.entries?.let(session.manager::hydrate)
    }

    suspend fun compact(instructions: String? = null): CompactionResult? =
        own(Active(binding.sessionId, acceptsMessages = false)) { session.compact(instructions, it.signal) }

    private suspend fun requireLocalSession() {
        if (durable?.store?.isManagedSession(binding.sessionId) == true) {
            throw SubmissionConflict("Managed sessions require supervised delivery")
        }
    }

    /** Background compaction records a durable task that ordinary abort does not cancel. */
    suspend fun compactInBackground(instructions: String? = null): CompactionResult? {
        requireLocalSession()
        recordBackgroundCompaction(TaskStatus.RUNNING)
        val busy = control.withLock { active != null }
        if (busy) {
            backgroundCompactRequested = true
            pendingBackgroundCompact = instructions
            return null
        }
        launchBackgroundCompaction(instructions)
        return null
    }

    private fun persistTool(registration: Registration, tool: AgentTool): AgentTool {
        val runtime = durable ?: return tool
        // In supervised batches an outstanding reservation blocks subsequent writes. Finish each
        // effect before checking the next so a live sibling cannot be mistaken for a lost result.
        val mode = if (runtime.supervisedRequest != null && registration.effect != Effect.READ) {
            ExecutionMode.SEQUENTIAL
        } else tool.executionMode
        return AgentTool(tool.declaration, mode, tool.prepareArguments) { id, args, signal, update ->
            val owner = currentCoroutineContext()[DurableToolOwner]?.taskId ?: observed.value?.id
            // A write whose earlier invocation has an unknown outcome must not run again under a new id.
            if (registration.effect != Effect.READ) {
                refuseUnknownOutcome(registration.tool.name, args)
            }
            runtime.runner.enqueue(
                runtime.lease,
                TaskRecord(
                    id = id,
                    sessionId = binding.sessionId,
                    kind = TaskKind.TOOL_CALL,
                    ownerTaskId = owner,
                    replay = replayPolicyFor(registration.effect.name),
                    checkpoint = args,
                    status = TaskStatus.REQUESTED,
                ),
            )
            checkNotNull(runtime.runner.claim(runtime.lease, id)) { "Tool task was claimed by another writer" }
            try {
                withContext(DurableToolOwner(id)) { tool.execute(id, args, signal, update) }.also { result ->
                    runtime.runner.complete(
                        runtime.lease,
                        id,
                        args,
                        documents = listOf(
                            DurableDocumentWrite(
                                DocumentRef("tool-result", binding.sessionId, id),
                                result.fields,
                            ),
                        ),
                    )
                }
            } catch (failure: Throwable) {
                // A stopped supervisor hands an unfinished read to the next lease. Interrupt is
                // terminal and would make the original call id impossible to claim on redelivery.
                val handoff = runtime.supervisedRequest != null && registration.effect == Effect.READ &&
                    !currentCoroutineContext().isActive && !signal.aborted
                if (!handoff) runtime.runner.interrupt(runtime.lease, id, args)
                throw failure
            }
        }
    }

    private fun launchDeferredBackgroundCompaction() {
        if (!backgroundCompactRequested) return
        backgroundCompactRequested = false
        val instructions = pendingBackgroundCompact
        pendingBackgroundCompact = null
        launchBackgroundCompaction(instructions)
    }

    private fun launchBackgroundCompaction(instructions: String?) {
        backgroundCompactJob?.cancel()
        runningBackgroundCompactInstructions = instructions
        backgroundCompactJob = backgroundJobs.async { finishBackgroundCompaction(instructions) }
    }

    private suspend fun awaitBackgroundCompactionIfNeeded(extraTokens: Int = 0) {
        val job = backgroundCompactJob ?: return
        if (nextRequestNeedsSummary(extraTokens)) {
            job.await()
            backgroundCompactJob = null
            return
        }
        job.cancel()
        job.join()
        backgroundCompactJob = null
        pendingBackgroundCompact = runningBackgroundCompactInstructions
        backgroundCompactRequested = true
    }

    private fun nextRequestNeedsSummary(extraTokens: Int = 0): Boolean {
        val settings = compactSettings ?: return false
        if (!settings.enabled) return false
        val usage = session.contextUsage()
        val window = compactWindow ?: usage?.contextWindow ?: return false
        val tokens = usage?.tokens
            ?: session.manager.buildSessionContext().messages.sumOf { estimateTokens(it) }
        return shouldCompact(tokens + extraTokens, window, settings)
    }

    private suspend fun finishBackgroundCompaction(instructions: String?): CompactionResult? {
        val result = try {
            compact(instructions)
        } catch (_: IllegalStateException) {
            null
        }
        recordBackgroundCompaction(TaskStatus.COMPLETED)
        return result
    }

    private suspend fun recordBackgroundCompaction(status: TaskStatus) {
        val runtime = durable ?: return
        runtime.store.commit(runtime.lease) {
            putTask(
                TaskRecord(
                    id = "compact-${binding.sessionId}",
                    sessionId = binding.sessionId,
                    kind = TaskKind.COMPACTION,
                    background = true,
                    replay = ReplayPolicy.SAFE,
                    checkpoint = buildJsonObject { put("background", true) },
                    status = status,
                )
            )
        }
    }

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

    /** Abort the in-flight prompt so a durable cancel signal can settle at the next boundary. */
    suspend fun abortActive(): Boolean = control.withLock {
        val run = active ?: return@withLock false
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

    private suspend fun execute(
        run: Active, text: String?, recover: Boolean = false, previous: List<Message> = emptyList(), settled: Boolean = false,
    ): RunResult {
        own(run, recover) {
            if (recover && !settled && text == null) recoverInterruptedTurn(it.signal)
            run.returned = when {
                settled -> previous
                text == null -> previous + session.resume(it.signal)
                else -> session.prompt(text, it.signal)
            }
        }
        launchDeferredBackgroundCompaction()
        return run.result()
    }

    private suspend fun <T> own(run: Active, recover: Boolean = false, block: suspend (Active) -> T): T {
        control.withLock {
            check(!closed) { "Session is closed" }
            check(active == null && (replacement == null || replacement === run)) { "A prompt is already active" }
            replacement = null
            active = run
            observed.value = run.attempt
        }
        var completion = TaskStatus.COMPLETED
        var started = false
        var handedOff = false
        try {
            // A managed turn must pass the supervisor's evidence check before recovery mutates any task.
            if (run.submission == null || durable?.supervisedRequest != run.submission.id) requireLocalSession()
            if (recover) durable?.runner?.resumeUnfinished(durable.lease)
            durable?.store?.commit(durable.lease) {
                val ref = activeSubmission(binding.sessionId)
                val pending = document(ref)
                if (pending != null && (pending != run.submission?.observed || pending.string("attemptId") != run.attempt.id)) {
                    throw SubmissionConflict("Resume the pending submission before starting another prompt")
                }
                val current = task(run.attempt.id)
                check(current == null || (recover && current.status == TaskStatus.REQUESTED)) { "Attempt is already settled" }
                run.submission?.let {
                    if (submission(it.id) != it.observed) throw SubmissionConflict("Submission changed during acceptance")
                    val accepted = it.record(run.attempt, "pending")
                    recordSubmission(it.id, accepted)
                    putDocument(ref, accepted)
                }
                putTask(
                    TaskRecord(
                        id = run.attempt.id,
                        sessionId = binding.sessionId,
                        kind = TaskKind.EXTENSION,
                        replay = ReplayPolicy.SAFE,
                        checkpoint = buildJsonObject {
                            put("attempt", run.attempt.id)
                            run.submission?.let { put("requestId", it.id) }
                        },
                        status = TaskStatus.RUNNING,
                    )
                )
            }
            started = true
            return block(run)
        } catch (failure: Throwable) {
            // Stopping the supervisor releases the writer for another process. Only an explicit
            // attempt stop may cancel a managed submission and its children during shutdown.
            handedOff = durable?.supervisedRequest != null && !currentCoroutineContext().isActive && !run.signal.aborted
            completion = TaskStatus.INTERRUPTED
            throw failure
        } finally {
            withContext(NonCancellable) {
                val retired = try {
                    control.withLock {
                        // Never deliver accepted input to a different attempt after a stop or explicit end.
                        if (run.acceptsMessages) {
                            run.steering = session.steeringMessages()
                            run.followUps = session.followUpMessages()
                            session.clearAllQueues()
                        }
                        active = null
                        observed.value = null
                        nested.clear()
                        if (started && !handedOff) durable?.let { runtime ->
                            if (run.signal.aborted) runtime.runner.cancelTree(runtime.lease, run.attempt.id)
                            val cancelled = runtime.store.commit(runtime.lease) {
                                val current = checkNotNull(task(run.attempt.id))
                                val cancelled = current.status == TaskStatus.CANCELLED
                                if (current.status == TaskStatus.RUNNING) putTask(current.copy(status = completion))
                                run.submission?.let {
                                    val accepted = it.record(run.attempt, "pending")
                                    if (document(activeSubmission(binding.sessionId)) != accepted || submission(it.id) != accepted) {
                                        throw SubmissionConflict("Submission ownership changed during execution")
                                    }
                                    val succeeded = current.status == TaskStatus.RUNNING && completion == TaskStatus.COMPLETED
                                    // A cancelled attempt keeps its cancelled status and still persists the first result.
                                    val result = if (succeeded || cancelled) run.result(cancelled || run.signal.aborted) else null
                                    val status = when {
                                        cancelled -> "cancelled"
                                        result != null -> "completed"
                                        else -> "interrupted"
                                    }
                                    val archived = it.record(run.attempt, status, result)
                                    // The inbox may be acknowledged by a different JVM. Identical text on
                                    // a sibling branch is not proof that the same answer is selected.
                                    recordSubmission(it.id, if (runtime.supervisedRequest != null && result != null) {
                                        JsonObject(archived + ("resultLeafId" to JsonPrimitive(this@ExecutionHost.leafId)))
                                    } else archived)
                                    putDocument(activeSubmission(binding.sessionId), null)
                                    if (succeeded) retireSupersededModels(it.id, run.attempt.id)
                                }
                                cancelled
                            }
                            if (cancelled) run.signal.abort()
                        }
                        pending?.let { pending = null; schedule(it) }
                    }
                } finally {
                    run.done.complete(Unit)
                }
                retired?.dispose()
            }
        }
    }

    // A summary shares the approved stream, options, level and cancellation of this attempt.
    // On resume there is no live route. Ask the installed router before sending any history.
    private fun hostSummarizer(selected: Model, options: JsonObject) = Summarizer { prompt, signal ->
        val run = checkNotNull(active) { "Summarization requires an active attempt" }
        if (signal.aborted) throw kotlinx.coroutines.CancellationException("Summarization aborted")
        val level = session.state.thinkingLevel
        val summary = if (virtualKey == null) {
            modelSummarizer(selected, trackedStream(innerStream, "summary"), level, binding.sessionId, options)
        } else {
            val route = run.approvedRoute ?: resolveVirtual(level, session.state.messages, signal)
                ?: return@Summarizer virtualStop(selected, aborted = signal.aborted)
            run.approvedRoute = route
            val (target, thinking) = route
            modelSummarizer(target.model, trackedStream(target.stream, "summary"), thinking, binding.sessionId, target.options)
        }
        summary.summarize(prompt, signal)
    }

    // Route once per request so the loop records the physical model and clamped thinking level.
    private suspend fun prepareVirtual(context: AgentContext, signal: AbortSignal): TurnUpdate? {
        if (virtualKey == null) return null
        val selected = session.state
        // Reset the loop model on failure so a previous turn's route cannot be reused.
        val choice = if (signal.aborted) null else resolveVirtual(selected.thinkingLevel, context.messages, signal)
        // Compaction can run during prepareRoutedContext, before the first provider byte.
        checkNotNull(active).approvedRoute = choice
        return TurnUpdate(
            context = choice?.let { session.prepareRoutedContext(context, it.first.model, signal) },
            model = choice?.first?.model ?: selected.model,
            thinkingLevel = choice?.second ?: selected.thinkingLevel,
        )
    }

    private suspend fun dispatchVirtual(
        selected: Model,
        request: ModelRequest,
        emit: suspend (AssistantFrame) -> Unit,
    ): Message {
        if (request.signal.aborted) return virtualStop(selected, aborted = true)
        val target = approvedTarget(request.model) ?: return virtualStop(selected, aborted = false)
        return target.stream.stream(request.copy(model = target.model, options = target.options), emit)
    }

    private suspend fun resolveVirtual(
        thinkingLevel: String,
        messages: List<Message>,
        signal: AbortSignal,
    ): Pair<HostModelTarget, String>? {
        val key = virtualKey ?: return failRoute()
        val router = installed.value.routers[key] ?: return failRoute()
        val choice = try {
            signal.awaitCallback {
                router(PluginRouteCall(key, thinkingLevel, previousTarget(messages), targetKeys, signal))
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (signal.aborted) return null
            return failRoute()
        }
        if (choice.model.type != "chat" || choice.thinkingLevel?.isBlank() == true) return failRoute()
        val target = approvedTarget(choice.model.provider, choice.model.id) ?: return failRoute()
        return target to clampThinkingLevel(target.model, choice.thinkingLevel ?: thinkingLevel)
    }

    private fun failRoute(): Pair<HostModelTarget, String>? {
        pluginError.value = "virtual model routing failed"
        return null
    }

    private fun approvedTarget(model: Model): HostModelTarget? =
        if (isVirtualModel(model)) null else approvedTarget(model.provider, model.id)

    private fun approvedTarget(provider: String, id: String): HostModelTarget? =
        approvedTargets.firstOrNull { it.model.provider == provider && it.model.id == id }

    private fun lookupApproved(provider: String, id: String): Model? = approvedTarget(provider, id)?.model

    private fun previousTarget(messages: List<Message>): ModelKey? {
        val latest = findLatestResponse(messages.map { it.fields }) ?: return null
        if (isVirtualModel(latest)) return null
        val provider = latest.string("provider") ?: return null
        val id = latest.string("model") ?: return null
        if (approvedTarget(provider, id) == null) return null
        return ModelKey(provider, id)
    }

    private fun virtualStop(selected: Model, aborted: Boolean) = Message.assistant(
        selected, emptyList(), if (aborted) StopReason.ABORTED else StopReason.ERROR,
        error = if (aborted) "Request aborted" else "Virtual model routing failed",
    )
}

private fun receiptMatches(
    stored: cc.unitmesh.autodev.durable.DurableReceipt,
    call: ToolCall,
    prepared: JsonObject? = null,
): Boolean {
    val tool = stored.intent.string("tool")
    if (tool != null && tool != call.name) return false
    val arguments = stored.intent["arguments"]
    return arguments == null || arguments == call.arguments || (prepared != null && arguments == prepared)
}

private fun Model.hasIdentity() = !fields.string("provider").isNullOrBlank() && !fields.string("id").isNullOrBlank()

private fun freezeModelTargets(model: Model, targets: List<HostModelTarget>): List<HostModelTarget> {
    if (targets.isEmpty()) {
        require(!isVirtualModel(model)) { "Virtual model requires approved targets" }
        return emptyList()
    }
    require(isVirtualModel(model) && isModelType(model, "chat") && model.hasIdentity()) {
        "Virtual routing requires a pi-virtual model"
    }
    val keys = mutableSetOf<Pair<String, String>>()
    return targets.map { target ->
        require(!isVirtualModel(target.model) && isModelType(target.model, "chat")) { "Physical chat target required" }
        require(target.model.hasIdentity() && !target.model.fields.string("api").isNullOrBlank()) { "Physical chat target required" }
        require(target.model.provider != model.provider || target.model.id != model.id) {
            "Physical target conflicts with the virtual model"
        }
        require(keys.add(target.model.provider to target.model.id)) { "Duplicate model target" }
        target
    }
}

private fun memoizingAuthorizer(authorizer: Authorizer, durable: DurableRuntime?): Authorizer {
    if (durable == null) return authorizer
    return Authorizer { operation ->
        val key = MemoKey(
            listOf(
                operation.key.callId, operation.toolName, operation.version, operation.effect.name,
                operation.binding.principal, operation.binding.target, operation.binding.workspace,
                operation.arguments.toString(),
            ).joinToString("|"),
            "authorize",
        )
        durable.runner.get(durable.sessionId, key)?.let { stored ->
            return@Authorizer if (stored["allow"] == JsonPrimitive(true)) Permission.Allow
            else Permission.Deny(stored.string("reason").orEmpty())
        }
        val permission = authorizer.authorize(operation)
        durable.runner.putIfAbsent(
            durable.lease, key,
            buildJsonObject {
                put("allow", permission is Permission.Allow)
                if (permission is Permission.Deny) put("reason", permission.reason)
            },
        )
        permission
    }
}

private fun memoizingHooks(hooks: SessionHooks?, durable: DurableRuntime?): SessionHooks? {
    if (hooks == null || durable == null) return hooks
    return SessionHooks(
        handles = hooks.handles,
        onEntry = hooks.onEntry,
        onError = hooks.onError,
    ) { event, preview ->
        val taskId = event.messageEntryId
            ?: "${event.phase.wireName}-${event.turnIndex}-${event.message?.fields?.string("timestamp") ?: "turn"}"
        val key = MemoKey(taskId, event.phase.wireName)
        durable.runner.get(durable.sessionId, key)?.let { return@SessionHooks decodeDecision(it) }
        val decision = hooks.onBoundary(event, preview)
        durable.runner.putIfAbsent(durable.lease, key, encodeDecision(decision))
        decision
    }
}

private fun encodeDecision(decision: BoundaryDecision) = buildJsonObject {
    put("continueRun", decision.continueRun)
    putJsonArray("entries") { decision.entries.forEach { add(it) } }
}

private fun decodeDecision(value: JsonObject) = BoundaryDecision(
    entries = value["entries"]?.jsonArray?.map { it.jsonObject }.orEmpty(),
    continueRun = value["continueRun"] == JsonPrimitive(true),
)
