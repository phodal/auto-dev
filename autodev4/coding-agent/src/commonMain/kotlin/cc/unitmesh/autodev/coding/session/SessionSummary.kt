package cc.unitmesh.autodev.coding.session

import kotlinx.serialization.json.*

/** Incremental listing metadata. Keep searchable text, not the transcript or attachments. */
internal class SessionSummary {
    var name: String? = null
        private set
    var messageCount = 0
        private set
    var firstMessage: String? = null
        private set
    var lastActivity = 0L
        private set
    private val messages = StringBuilder()
    val allMessagesText get() = messages.toString()

    fun accept(entry: JsonObject) {
        if (entry.type == "session_info") name = entry.text("name")?.trim()?.takeIf { it.isNotEmpty() }
        if (entry.type != "message") return
        messageCount++
        if (!entry.isConversation) return
        val message = entry.message ?: return
        val content = message["content"] ?: return
        val time = (message["timestamp"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
        lastActivity = maxOf(lastActivity, time ?: entry.timeMillis())
        val text = when (content) {
            is JsonPrimitive -> content.contentOrNull.orEmpty()
            is JsonArray -> content.filterIsInstance<JsonObject>().filter { it.type == "text" }
                .mapNotNull { it.text("text") }.joinToString(" ")
            else -> return
        }
        if (text.isEmpty()) return
        if (firstMessage == null && message.text("role") == "user") firstMessage = text
        if (messages.isNotEmpty()) messages.append(' ')
        messages.append(text)
    }
}
