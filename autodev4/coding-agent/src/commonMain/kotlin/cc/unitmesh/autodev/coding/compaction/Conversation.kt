package cc.unitmesh.autodev.coding.compaction

import cc.unitmesh.autodev.ai.objects
import cc.unitmesh.autodev.coding.bashText
import cc.unitmesh.autodev.coding.session.text
import cc.unitmesh.autodev.coding.session.type
import cc.unitmesh.autodev.coding.tools.sliceHead
import kotlinx.serialization.json.*

class FileOperations(
    val read: MutableSet<String> = linkedSetOf(),
    val written: MutableSet<String> = linkedSetOf(),
    val edited: MutableSet<String> = linkedSetOf(),
) {
    internal fun inherit(entry: JsonObject) {
        if (entry.text("fromHook") == "true") return
        val details = entry["details"] as? JsonObject ?: return
        fun paths(key: String) = (details[key] as? JsonArray).orEmpty().mapNotNull { it.pathString() }
        read.addAll(paths("readFiles"))
        edited.addAll(paths("modifiedFiles"))
    }
}

private fun JsonElement?.pathString() =
    (this as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() }?.content

fun extractFileOpsFromMessage(message: JsonObject, fileOps: FileOperations) {
    val calls = when (message.text("role")) {
        "assistant" -> message.objects("content").filter { it.type == "toolCall" }
        "toolResult" -> (message["nestedCalls"] as? JsonObject)?.objects("calls").orEmpty()
            .filter { it.text("status") == "ok" }
        else -> return
    }
    for (call in calls) {
        val path = (call["arguments"] as? JsonObject)?.get("path").pathString() ?: continue
        when (call.text("name")) {
            "read" -> fileOps.read.add(path)
            "write" -> fileOps.written.add(path)
            "edit" -> fileOps.edited.add(path)
        }
    }
}

data class CompactionDetails(val readFiles: List<String>, val modifiedFiles: List<String>) {
    fun toJson() = buildJsonObject {
        put("readFiles", JsonArray(readFiles.map { JsonPrimitive(it) }))
        put("modifiedFiles", JsonArray(modifiedFiles.map { JsonPrimitive(it) }))
    }
}

fun computeFileLists(operations: FileOperations): CompactionDetails {
    val modified = operations.edited + operations.written
    return CompactionDetails((operations.read - modified).sorted(), modified.sorted())
}

fun formatFileOperations(readFiles: List<String>, modifiedFiles: List<String>) = buildString {
    fun section(name: String, paths: List<String>) {
        if (paths.isNotEmpty()) append("\n\n<$name>\n" + paths.joinToString("\n") + "\n</$name>")
    }
    section("read-files", readFiles)
    section("modified-files", modifiedFiles)
}

private fun renderCall(call: JsonObject): String {
    val args = (call["arguments"] as? JsonObject).orEmpty().entries.joinToString(", ") { (k, v) -> "$k=$v" }
    return call.text("name").orEmpty() + "($args)"
}

private const val RESULT_LIMIT = 2000

/** Render only visible text and tool activity. Never send thinking or image payloads to the summarizer. */
fun serializeConversation(messages: List<JsonObject>): String = buildList<String> {
    for (message in messages) {
        val blocks = message.objects("content")
        val texts = blocks.filter { it.type == "text" }.map { it.text("text").orEmpty() }
        val content = message.text("content") ?: texts.joinToString("")
        when (val role = message.text("role")) {
            "user", "custom" -> if (content.isNotEmpty()) add("[User]: $content")
            "bashExecution" -> if (message.text("excludeFromContext") != "true") add("[User]: " + bashText(message))
            "branchSummary", "compactionSummary" -> {
                val intro = if (role == "branchSummary") "The following is a summary of a branch that this conversation came back from:"
                    else "The conversation history before this point was compacted into the following summary:"
                add("[User]: $intro\n\n<summary>\n" + message.text("summary") + "\n</summary>")
            }
            "assistant" -> {
                if (texts.isNotEmpty()) add("[Assistant]: " + texts.joinToString("\n"))
                else if (content.isNotEmpty()) add("[Assistant]: $content")
                val calls = blocks.filter { it.type == "toolCall" }
                if (calls.isNotEmpty()) add("[Assistant tool calls]: " + calls.joinToString("; ", transform = ::renderCall))
            }
            "toolResult" -> if (content.isNotEmpty()) {
                val extra = content.length - RESULT_LIMIT
                val text = if (extra <= 0) content else sliceHead(content, RESULT_LIMIT) +
                    "\n\n[... $extra more characters truncated]"
                add("[Tool result]: $text")
            }
        }
    }
}.joinToString("\n\n")
