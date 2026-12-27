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
    val beforeCompact: suspend (CompactionPreparation, CompactionReason, AbortSignal, String?) -> CompactionDecision =
        { _, _, _, _ -> CompactionDecision.Default }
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
                config.beforeCompact(it, reason, signal, instructions)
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

    suspend fun beforeRequest(signal: AbortSignal) {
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
        perform: suspend (CompactionReason, Boolean) -> Boolean
    ): Boolean {
        val config = policy() ?: return false
        if (!config.settings.enabled || (skipAborted && message.stopReason == StopReason.ABORTED)) return false
        val model = model()
        val window = contextWindow
        val branch = manager.getBranch()
        val checkpoint = branch.indexOfLast { it.type == "compaction" }
        val index = branch.indexOfLast { it.message == message.fields }
        fun stale(value: Message, position: Int): Boolean {
            if (checkpoint < 0) return false
            if (position >= 0) return position < checkpoint
            val time = value.fields.string("timestamp")?.toLongOrNull() ?: return false
            return time <= branch[checkpoint].timeMillis()
        }
        if (stale(message, index)) return false
        val sameModel = message.fields.string("provider") == model.provider && message.fields.string("model") == model.id
        val projection = manager.buildSessionProjection()
        val projected = index < 0 || projection.entries.any {
            it.sourceEntry.entryId == branch[index].entryId && it.messages.isNotEmpty()
        }
        val edited = index >= 0 && branch.drop(index + 1).any { it.type == "context_edit" }
        val overflow = sameModel && projected && (isContextOverflow(message) || (!edited && isContextOverflow(message, window)))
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
