package cc.unitmesh.autodev.host.delegation

import kotlinx.serialization.Serializable

@Serializable
data class ConversationRef(val id: String) {
    init { require(id.matches(Regex("chat-[a-f0-9]{64}"))) }
}

@Serializable
data class ExternalThread(val id: String, val title: String)

@Serializable
data class ThreadPage(val threads: List<ExternalThread>, val next: String?)

@Serializable
enum class Speaker { USER, ASSISTANT }

@Serializable
data class ExternalMessage(val speaker: Speaker, val text: String, val truncated: Boolean = false)

/** Chronological within a page. The initial page contains the latest messages. */
@Serializable
data class HistoryPage(val thread: ExternalThread, val messages: List<ExternalMessage>, val earlier: String?)

@Serializable
data class OpenConversation(val ref: ConversationRef, val history: HistoryPage)

data class PageRequest(val cursor: String? = null, val limit: Int = 20) {
    init { require(limit in 1..100 && (cursor == null || cursor.length in 1..4096)) }
}

/** OPEN grants history access. SEND additionally permits a new turn on that same thread.
 * Invoke beforeSend exactly once after validating the thread and immediately before delivery.
 */
interface ConversationProvider : AgentEndpoint {
    suspend fun threads(page: PageRequest): ThreadPage
    suspend fun history(thread: String, page: PageRequest): HistoryPage
    suspend fun send(thread: String, key: ExecutionRef, prompt: String, beforeSend: suspend () -> Unit): Observation
}
