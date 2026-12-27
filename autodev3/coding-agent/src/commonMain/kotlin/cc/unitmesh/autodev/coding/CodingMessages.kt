package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.session.text
import kotlin.time.Instant
import kotlinx.serialization.json.*

const val COMPACTION_SUMMARY_PREFIX =
    "The conversation history before this point was compacted into the following summary:\n\n<summary>\n"
const val COMPACTION_SUMMARY_SUFFIX = "\n</summary>"
const val BRANCH_SUMMARY_PREFIX =
    "The following is a summary of a branch that this conversation came back from:\n\n<summary>\n"
const val BRANCH_SUMMARY_SUFFIX = "</summary>"

fun bashTruncationNote(message: JsonObject): String {
    val path = message.text("fullOutputPath")
    val error = message.text("fullOutputError")
    return when {
        !path.isNullOrEmpty() -> "Output truncated. Full output: $path"
        !error.isNullOrEmpty() -> "Output truncated. Could not save the full output: $error"
        else -> "Output truncated"
    }
}

internal fun bashText(message: JsonObject) = bashExecutionToText(message)

fun bashExecutionToText(message: JsonObject) = buildString {
    append("Ran `").append(message.text("command")).append("`\n")
    val output = message.text("output")
    append(if (output.isNullOrEmpty()) "(no output)" else "```\n$output\n```")
    val code = message.text("exitCode")
    if (message.text("cancelled") == "true") append("\n\n(command cancelled)")
    else if (code != null && code != "0") append("\n\nCommand exited with code $code")
    if (message.text("truncated") == "true") append("\n\n[${bashTruncationNote(message)}]")
}

private fun codingMessage(role: String, timestamp: String, fields: JsonObjectBuilder.() -> Unit) =
    Message(buildJsonObject {
        put("role", role)
        fields()
        put("timestamp", Instant.parseOrNull(timestamp)?.toEpochMilliseconds() ?: 0L)
    })

fun createBranchSummaryMessage(summary: String, fromId: String?, timestamp: String) =
    codingMessage("branchSummary", timestamp) {
        put("summary", summary)
        put("fromId", fromId)
    }

fun createCompactionSummaryMessage(summary: String, tokensBefore: Int, timestamp: String) =
    codingMessage("compactionSummary", timestamp) {
        put("summary", summary)
        put("tokensBefore", tokensBefore)
    }

fun createCustomMessage(
    customType: String, content: JsonElement, display: Boolean, details: JsonElement?, timestamp: String,
) = codingMessage("custom", timestamp) {
    put("customType", customType)
    put("content", content)
    put("display", display)
    details?.let { put("details", it) }
}

/** The model sees content, never a plugin's private details, display settings or the journal. */
internal fun toLlmMessage(message: Message): Message? {
    val fields = message.fields
    fun user(content: JsonElement) = Message(buildJsonObject {
        put("role", "user")
        put("content", content)
        put("timestamp", fields["timestamp"] ?: JsonPrimitive(0))
    })
    fun text(value: String) = user(JsonArray(listOf(textBlock(value))))
    return when (message.role) {
        "bashExecution" -> if (fields["excludeFromContext"] == JsonPrimitive(true)) null
            else text(bashExecutionToText(fields))
        "custom" -> when (val content = message.content) {
            is JsonPrimitive -> text(content.content)
            else -> user(content)
        }
        "branchSummary" -> text(BRANCH_SUMMARY_PREFIX + fields.string("summary").orEmpty() + BRANCH_SUMMARY_SUFFIX)
        "compactionSummary" -> text(COMPACTION_SUMMARY_PREFIX + fields.string("summary").orEmpty() + COMPACTION_SUMMARY_SUFFIX)
        else -> message.takeIf { it.isModelMessage }
    }
}

fun convertToLlm(messages: List<Message>): List<Message> = messages.mapNotNull(::toLlmMessage)

fun codingMessages(history: List<Message>): List<Message> = convertToLlm(history)
