package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.Agent
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.compaction.estimateProjectedContextTokens
import cc.unitmesh.autodev.coding.session.*
import kotlinx.serialization.json.*

enum class BoundaryPhase(val wireName: String) { TURN_END("turn_end"), BEFORE_SETTLE("agent_before_settle") }

data class BoundaryEvent(
    val phase: BoundaryPhase, val outcome: String, val turnIndex: Int, val message: Message?,
    val messageEntryId: String?, val toolResults: List<Message>, val toolResultEntryIds: List<String>
)

data class BoundaryContext(
    val projection: SessionProjection, val llmMessages: List<Message>, val pendingMessages: List<Message>,
    val canContinue: Boolean
)

data class BoundaryDecision(val entries: List<JsonObject> = emptyList(), val continueRun: Boolean = false)

class SessionHooks(
    val handles: (BoundaryPhase) -> Boolean = { true },
    val onEntry: suspend (JsonObject) -> Unit = {},
    val onError: (BoundaryPhase, String) -> Unit = { _, error -> throw IllegalArgumentException(error) },
    val onBoundary: suspend (BoundaryEvent, (List<JsonObject>) -> BoundaryContext) -> BoundaryDecision
)

/** Journal drafts must be validated together against this branch before the first entry is committed. */
fun SessionManager.applyDrafts(drafts: List<JsonObject>): List<JsonObject> {
    if (!supportsBatchCommit) return appendDrafts(drafts)
    val planned = planDrafts(drafts)
    commitJournal(planned, planned.lastOrNull()?.entryId ?: leafId)
    publishCommitted(planned)
    return planned
}

private fun SessionManager.planDrafts(drafts: List<JsonObject>): List<JsonObject> {
    val copy = SessionManager.inMemory(cwd, sessionId, listOf(header) + getEntries())
    if (leafId == null) copy.resetLeaf() else copy.branch(checkNotNull(leafId))
    val before = copy.entryCount
    copy.appendDrafts(drafts)
    return copy.getEntries().drop(before)
}

private fun SessionManager.appendDrafts(drafts: List<JsonObject>): List<JsonObject> = drafts.map { draft ->
    fun text(key: String) = requireNotNull(draft.string(key)) { "Missing $key" }
    val id = when (draft.type) {
        "custom" -> appendCustomEntry(text("customType"), draft["data"])
        "custom_message" -> appendCustomMessageEntry(text("customType"), requireNotNull(draft["content"]),
            draft["display"] == JsonPrimitive(true), draft["details"])
        "context_edit" -> {
            val value = requireNotNull(draft["replacement"])
            appendContextEdit(text("targetId"), if (value == JsonNull) null else value.jsonObject)
        }
        "compaction" -> {
            val kept = draft.string("firstKeptEntryId")
            val branch = getBranch()
            require(kept == null || branch.any { it.entryId == kept }) { "Compaction references another branch" }
            val tokens = estimateProjectedContextTokens(buildSessionProjection(), branch).tokens
            appendCompaction(text("summary"), kept, tokens, draft["details"], true, draft["usage"] as? JsonObject)
        }
        else -> throw IllegalArgumentException("Unsupported boundary entry: ${draft.type}")
    }
    checkNotNull(getEntry(id))
}

internal class SessionBoundaries(
    private val manager: SessionManager,
    private val agent: Agent,
    private val hooks: SessionHooks?
) {
    private var turn = 0
    private var previous: String? = null
    private val pending = ArrayDeque<Message>()
    var settling = false
        private set

    fun begin() {
        previous = null
        turn = 0
    }

    fun defer(message: Message) {
        require(message.role == "custom")
        pending.add(message)
    }

    private fun preview(phase: BoundaryPhase, drafts: List<JsonObject>): BoundaryContext {
        val snapshot = if (drafts.isEmpty()) manager else {
            val copy = SessionManager.inMemory(manager.cwd, entries = listOf(manager.header) + manager.getBranch())
            copy.applyDrafts(drafts)
            copy
        }
        val projection = snapshot.buildSessionProjection()
        val llm = codingMessages(projection.context.messages.map(::Message))
        val tail = llm.lastOrNull()?.role
        val runnable = llm.any { it.role != "system" } && tail != "assistant"
        return BoundaryContext(
            projection, llm, agent.peekQueuedMessages() + pending,
            runnable || pending.isNotEmpty() ||
                (agent.hasQueuedMessages() && (phase == BoundaryPhase.TURN_END || tail == "assistant"))
        )
    }

    private fun refresh() = agent.replaceMessages(manager.buildSessionContext().messages.map(::Message))

    private fun flush() {
        if (pending.isEmpty()) return
        try {
            while (pending.isNotEmpty()) {
                val message = pending.first()
                manager.appendCustomMessageEntry(requireNotNull(message.fields.string("customType")), message.content,
                    message.fields["display"] == JsonPrimitive(true), message.fields["details"])
                pending.removeFirst()
            }
        } finally {
            refresh()
        }
    }

    suspend fun turnEnd(message: Message, results: List<Message>, sourceId: String?): Boolean {
        if (sourceId == null || previous == sourceId) return false
        previous = sourceId
        val index = turn++
        if (hooks?.handles?.invoke(BoundaryPhase.TURN_END) != true) return false
        val path = manager.getBranch()
        val ids = results.mapNotNull { result -> path.lastOrNull { it.message == result.fields }?.entryId }
        return dispatch(BoundaryPhase.TURN_END, index, message, sourceId, results, ids)
    }

    suspend fun beforeSettle(message: Message): Boolean {
        if (hooks?.handles?.invoke(BoundaryPhase.BEFORE_SETTLE) != true) {
            flush()
            return agent.hasQueuedMessages()
        }
        settling = true
        return try {
            dispatch(BoundaryPhase.BEFORE_SETTLE, turn, message, null, emptyList(), emptyList())
        } finally {
            settling = false
        }
    }

    private suspend fun dispatch(
        phase: BoundaryPhase, index: Int, message: Message, sourceId: String?,
        results: List<Message>, ids: List<String>
    ): Boolean {
        val callbacks = checkNotNull(hooks)
        val outcome = when (message.stopReason) {
            StopReason.ERROR -> "error"
            StopReason.ABORTED -> "aborted"
            else -> "success"
        }
        val event = BoundaryEvent(phase, outcome, index, message, sourceId, results, ids)
        val decision = callbacks.onBoundary(event) { preview(phase, it) }
        if (decision.entries.isNotEmpty()) {
            try {
                preview(phase, decision.entries)
            } catch (failure: IllegalArgumentException) {
                callbacks.onError(phase, "Invalid boundary entries: ${failure.message}")
                return false
            }
            val entries = try {
                manager.applyDrafts(decision.entries)
            } finally {
                refresh()
            }
            for (entry in entries) callbacks.onEntry(entry)
        }
        if (settling) flush()
        if (!decision.continueRun && !(settling && agent.hasQueuedMessages())) return false
        if (preview(phase, emptyList()).canContinue) return true
        if (decision.continueRun) callbacks.onError(phase, "${phase.wireName} requested continuation without runnable model context")
        return false
    }
}
