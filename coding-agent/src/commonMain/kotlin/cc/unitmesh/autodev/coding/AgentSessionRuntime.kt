package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.contentText
import cc.unitmesh.autodev.ai.estimate.effectiveLevel
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.coding.session.entryId
import cc.unitmesh.autodev.coding.session.message
import cc.unitmesh.autodev.coding.session.text
import cc.unitmesh.autodev.coding.session.type
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class SessionChange { NEW, RESUME, FORK, QUIT }

/** A host binding owns the session and its cwd-dependent services. */
interface RuntimeSession {
    suspend fun abortAndWait()
    suspend fun shutdown(reason: SessionChange, target: String?)
    fun invalidate()
    suspend fun settle() {}
}

data class SessionReplacement<T : RuntimeSession>(
    val reason: SessionChange,
    val target: String?,
    val open: suspend () -> T
)

/** One owner serializes replacement and final shutdown. The host decides which sessions can be opened. */
class AgentSessionRuntime<T : RuntimeSession>(
    initial: T,
    private val retire: (previous: T, replacement: T) -> Unit = { _, _ -> }
) {
    private val changes = Mutex()
    private var closed = false
    var current: T = initial
        private set

    /** A null plan means the host vetoed the change. Invalid targets do not stop the current run. */
    suspend fun replace(
        prepare: suspend (T) -> SessionReplacement<T>?,
        rebind: suspend (T) -> Unit = {}
    ): Boolean {
        check(changes.tryLock()) { "A session change is already in progress" }
        try {
            check(!closed) { "Session runtime has been disposed" }
            val previous = current
            val plan = prepare(previous) ?: return false
            require(plan.reason != SessionChange.QUIT) { "Use dispose to quit" }
            previous.abortAndWait()
            // Create an unbound destination first so a failed factory leaves the current session usable.
            val next = plan.open()
            require(previous !== next) { "A session replacement requires a new binding" }
            try {
                previous.shutdown(plan.reason, plan.target)
                previous.invalidate()
            } catch (failure: Throwable) {
                try { next.invalidate() } finally { retire(next, previous) }
                throw failure
            }
            current = next
            retire(previous, next)
            rebind(next)
            return true
        } finally {
            changes.unlock()
        }
    }

    suspend fun dispose() = changes.withLock {
        if (closed) return@withLock
        closed = true
        withContext(NonCancellable) {
            try {
                current.abortAndWait()
                current.shutdown(SessionChange.QUIT, null)
            } finally {
                try { current.invalidate() } finally { current.settle() }
            }
        }
    }
}

data class SessionForkTarget(val leafId: String?, val selectedText: String? = null)

fun SessionManager.forkTarget(entryId: String, at: Boolean = false): SessionForkTarget {
    val entry = requireNotNull(getEntry(entryId)) { "Invalid entry ID for forking" }
    if (at) return SessionForkTarget(entryId)
    val message = entry.message
    require(entry.type == "message" && message?.text("role") == "user") { "Invalid entry ID for forking" }
    return SessionForkTarget(entry.text("parentId"), message["content"]?.let { contentText(it, "") }.orEmpty())
}

fun SessionManager.messagesForForking(): List<Pair<String, String>> = getEntries().mapNotNull { entry ->
    val message = entry.message ?: return@mapNotNull null
    if (entry.type != "message" || message.text("role") != "user") return@mapNotNull null
    val text = message["content"]?.let { contentText(it, "") } ?: return@mapNotNull null
    if (text.isEmpty()) null else entry.entryId to text
}

/** Keep stored reasoning preferences when resuming, subject to the selected model's capabilities. */
fun SessionManager.initializeSelection(
    model: Model?, requested: String?, perModel: String?, default: String?
): String {
    val branch = getBranch()
    val history = buildSessionContext()
    val continuing = history.messages.isNotEmpty()
    val savedLevel = branch.any { it.type == "thinking_level_change" }
    val preferred = if (continuing) history.thinkingLevel.takeIf { savedLevel } else perModel
    val level = if (model == null) "off" else effectiveLevel(model, requested ?: preferred ?: default ?: "medium")
    if (!continuing && model != null) appendModelChange(model.provider, model.id)
    if (!continuing || !savedLevel) appendThinkingLevelChange(level)
    return level
}
