package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.projection.isContextOverflow
import cc.unitmesh.autodev.ai.projection.isRecoverableLength
import cc.unitmesh.autodev.coding.compaction.*
import cc.unitmesh.autodev.coding.session.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject

data class CompactionPolicy(
    val summarizer: Summarizer,
    val settings: CompactionSettings = DEFAULT_COMPACTION_SETTINGS,
    val contextWindow: Int? = null,
    val beforeCompact: suspend (CompactionPreparation, CompactionReason, AbortSignal, String?, Boolean) -> CompactionDecision =
        { _, _, _, _, _ -> CompactionDecision.Default }
)

enum class CompactionReason { MANUAL, THRESHOLD, OVERFLOW }

sealed interface CompactionEvent {
    val reason: CompactionReason
    data class Start(override val reason: CompactionReason) : CompactionEvent
    data class End(
        override val reason: CompactionReason,
        val result: CompactionResult? = null,
        val aborted: Boolean = false,
        val willRetry: Boolean = false,
        val errorMessage: String? = null
    ) : CompactionEvent
}

/** Owned by one session. Recovery concerns the last model request, never a completed tool. */
internal class SessionCompaction(
    private val manager: SessionManager,
    private val policy: () -> CompactionPolicy?,
    private val model: () -> Model,
    private val lookupModel: ((String, String) -> Model?)?,
    private val projectBranch: () -> SessionProjection,
    private val refresh: () -> Unit
) {
    private val listeners = MutableStateFlow<Set<suspend (CompactionEvent) -> Unit>>(emptySet())
    private var attempted = false
    val contextWindow: Int? get() = policy()?.contextWindow ?: model().fields.string("contextWindow")?.toIntOrNull()
    fun begin() { attempted = false }

    fun subscribe(listener: suspend (CompactionEvent) -> Unit): () -> Unit {
        listeners.update { it + listener }
        return { listeners.update { it - listener } }
    }

    private suspend fun emit(event: CompactionEvent) {
        for (listener in listeners.value) listener(event)
    }

    suspend fun compact(
        reason: CompactionReason, retry: Boolean, signal: AbortSignal, instructions: String? = null
    ): CompactionResult? {
        val config = checkNotNull(policy()) { "No summarizer registered" }
        if (reason != CompactionReason.MANUAL && !config.settings.enabled) return null
        emit(CompactionEvent.Start(reason))
        val result = try {
            manager.compactSession(config.summarizer, config.settings, signal = signal, customInstructions = instructions) {
                config.beforeCompact(it, reason, signal, instructions, retry)
            }?.also { refresh() }
        } catch (failure: Exception) {
            val cancelled = failure is CancellationException || signal.aborted
            val message = when {
                cancelled -> "Compaction cancelled"
                reason != CompactionReason.MANUAL -> "Auto-compaction failed: ${failure.message}"
                else -> failure.message
            }
            emit(CompactionEvent.End(reason, aborted = cancelled, errorMessage = message))
            if (cancelled && reason == CompactionReason.MANUAL) throw CancellationException("Compaction cancelled")
            if (reason == CompactionReason.MANUAL || signal.aborted || (!cancelled && failure !is SummaryFailure)) throw failure
            return null
        }
        emit(CompactionEvent.End(reason, result, willRetry = retry && result != null))
        return result
    }

    suspend fun beforePrompt(signal: AbortSignal) {
        if (policy()?.settings?.enabled != true || manager.leafEntry?.type == "compaction") return
        val projection = manager.buildSessionProjection()
        val previous = projection.entries.lastOrNull { entry ->
            entry.messages.any { it.string("role") == "assistant" }
        }
        val message = previous?.messages?.lastOrNull { it.string("role") == "assistant" }?.let(::Message)
        if (previous != null && message != null && message.stopReason in listOf(StopReason.LENGTH, StopReason.ERROR)) {
            var handled = false
            check(message, projection.context.messages.map(::Message), sourceId = previous.sourceEntry.entryId) { reason, retry ->
                handled = true
                compact(reason, retry, signal)
                false
            }
            if (handled) return
        }
        beforeRequest(signal)
    }

    suspend fun beforeRequest(signal: AbortSignal) {
        // The next virtual request's window is only known once its route has been selected.
        if (isVirtualModel(model())) return
        val settings = policy()?.settings ?: return
        val window = contextWindow?.takeIf { it > 0 } ?: return
        if (!settings.enabled || signal.aborted || manager.leafEntry?.type == "compaction") return
        val usage = estimateProjectedContextTokens(manager.buildSessionProjection(), manager.getBranch())
        if (shouldCompact(usage.tokens, window, settings)) compact(CompactionReason.THRESHOLD, false, signal)
    }

    /** Return true only if the caller should start another assistant request. */
    suspend fun check(
        message: Message,
        messages: List<Message>,
        skipAborted: Boolean = true,
        sourceId: String? = null,
        live: Boolean = false,
        perform: suspend (CompactionReason, Boolean) -> Boolean
    ): Boolean {
        val config = policy() ?: return false
        if (!config.settings.enabled || (skipAborted && message.stopReason == StopReason.ABORTED)) return false
        val selected = model()
        val routed = isVirtualModel(selected)
        val model = if (!routed) selected else {
            val provider = message.fields.string("provider") ?: return false
            val id = message.fields.string("model") ?: return false
            lookupModel?.invoke(provider, id)?.takeUnless { isVirtualModel(it) } ?: return false
        }
        val window = if (routed) model.fields.string("contextWindow")?.toIntOrNull() else contextWindow
        val branch = manager.getBranch()
        val checkpoint = branch.indexOfLast { it.type == "compaction" }
        val index = branch.indexOfLast { if (sourceId != null) it.entryId == sourceId else it.message == message.fields }
        fun stale(value: Message, position: Int): Boolean {
            if (checkpoint < 0) return false
            if (position in 0 until checkpoint) return true
            val time = value.fields.string("timestamp")?.toLongOrNull() ?: return false
            // Imported or replayed provider results can be appended after an already newer checkpoint.
            val boundary = branch[checkpoint].timeMillis()
            // Fast local providers can finish in the same millisecond as the checkpoint.
            // Only the known current reply can break the tie by journal order.
            val justAppended = live && sourceId != null && position == index && position > checkpoint
            return time < boundary || (time == boundary && !justAppended)
        }
        if (stale(message, index)) return false
        val sameModel = message.fields.string("provider") == model.provider && message.fields.string("model") == model.id
        val projection = if (routed) projectBranch() else manager.buildSessionProjection()
        val projected = index < 0 || projection.entries.any {
            it.sourceEntry.entryId == branch[index].entryId && it.messages.any { item -> item.string("role") == "assistant" }
        }
        val edited = index >= 0 && branch.drop(index + 1).any { it.type == "context_edit" }
        val retained = index < 0 || branch.drop(index + 1).lastOrNull {
            it.type == "context_edit" && it.string("targetId") == branch[index].entryId
        }?.get("replacement") != kotlinx.serialization.json.JsonNull
        val overflow = sameModel && ((retained && isContextOverflow(message)) ||
            (projected && !edited && isContextOverflow(message, window)))
        val limit = model.fields.string("maxTokens")?.toIntOrNull() ?: 0
        if (overflow || (sameModel && projected && isRecoverableLength(message, limit))) {
            if (message.stopReason == StopReason.STOP) return perform(CompactionReason.OVERFLOW, false)
            if (attempted) {
                val error = if (overflow) "Context overflow recovery failed after one compact-and-retry attempt. " +
                    "Try reducing context or switching to a larger-context model."
                else "Truncated response recovery failed after one compact-and-retry attempt."
                emit(CompactionEvent.End(CompactionReason.OVERFLOW, errorMessage = error))
                return false
            }
            attempted = true
            if (index >= 0) {
                manager.appendContextEdit(branch[index].entryId, null)
                val calls = message.fields.objects("content").filter { it.string("type") == "toolCall" }
                    .mapNotNull { it.string("id") }.toSet()
                if (calls.isNotEmpty()) for (entry in branch.drop(index + 1)) {
                    val value = entry.message ?: continue
                    if (value.string("role") != "toolResult") break
                    if (value.string("toolCallId") in calls) manager.appendContextEdit(entry.entryId, null)
                }
                refresh()
            }
            return perform(CompactionReason.OVERFLOW, true)
        }

        if (window == null || window <= 0) return false
        val direct = (message.fields["usage"] as? JsonObject)?.let(::calculateContextTokens) ?: 0
        val tokens = when {
            projection.entries.any { it.sourceEntry.type == "context_edit" } ->
                estimateProjectedContextTokens(projection, branch).tokens
            message.stopReason != StopReason.ERROR && direct > 0 -> direct
            else -> {
                val estimate = estimateContextTokens(messages.map { it.fields })
                estimate.lastUsageIndex?.let { position ->
                    val source = messages[position]
                    if (stale(source, branch.indexOfLast { it.message == source.fields })) return false
                }
                estimate.tokens
            }
        }
        return shouldCompact(tokens, window, config.settings) && perform(CompactionReason.THRESHOLD, false)
    }
}
