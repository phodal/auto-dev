package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.session.text
import kotlinx.serialization.json.*

internal fun bashText(message: JsonObject) = buildString {
    append("Ran `" + message.text("command") + "`\n")
    val output = message.text("output")
    append(if (output.isNullOrEmpty()) "(no output)" else "```\n$output\n```")
    val code = message.text("exitCode")
    if (message.text("cancelled") == "true") append("\n\n(command cancelled)")
    else if (code != null && code != "0") append("\n\nCommand exited with code $code")
    if (message.text("truncated") == "true") {
        val note = message.text("fullOutputPath")?.let { ". Full output: $it" }
            ?: message.text("fullOutputError")?.let { ". Could not save the full output: $it" }.orEmpty()
        append("\n\n[Output truncated$note]")
    }
}

/** The model sees content, never a plugin's private details, display settings or the journal. */
fun codingMessages(history: List<Message>): List<Message> = history.mapNotNull { message ->
    val fields = message.fields
    fun user(content: JsonElement) = Message(buildJsonObject {
        put("role", "user")
        put("content", if (content is JsonPrimitive) JsonArray(listOf(textBlock(content.content))) else content)
        put("timestamp", fields["timestamp"] ?: JsonPrimitive(0))
    })
    when (message.role) {
        "bashExecution" -> if (fields["excludeFromContext"] == JsonPrimitive(true)) null
            else user(JsonPrimitive(bashText(fields)))
        "custom" -> user(message.content)
        "branchSummary", "compactionSummary" -> {
            val branch = message.role == "branchSummary"
            val heading = if (branch) "The following is a summary of a branch that this conversation came back from:"
                else "The conversation history before this point was compacted into the following summary:"
            val summary = fields.string("summary").orEmpty()
            user(JsonPrimitive(heading + "\n\n<summary>\n" + summary + (if (branch) "" else "\n") + "</summary>"))
        }
        else -> message.takeIf { it.isModelMessage }
    }
}
