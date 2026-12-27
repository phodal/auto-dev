package cc.unitmesh.autodev.ai.faux

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

internal fun tokens(chars: Int): Int = chars / 4 + if (chars % 4 == 0) 0 else 1

private fun Message.render(): String {
    val blocks = fields.objects("content")
    return when (role) {
        "system" -> buildList {
            val sections = (fields["sections"] as? JsonObject)?.values.orEmpty()
            val parts = listOf(text) + sections.mapNotNull { it.jsonPrimitive.contentOrNull }
            parts.filter { it.isNotEmpty() }.joinToString("\n\n").takeIf { it.isNotEmpty() }?.let { add(it) }
            fields.objects("toolsRemoved").forEach { add("tool-:$it") }
            fields.objects("toolsAdded").forEach { add("tool+:$it") }
        }.joinToString("\n")
        "assistant" -> blocks.joinToString("\n") {
            when (it.string("type")) {
                "text" -> it.string("text").orEmpty()
                "thinking" -> it.string("thinking").orEmpty()
                else -> "${it.string("name")}:${it["arguments"]}"
            }
        }
        else -> if (content is JsonPrimitive) text else buildList {
            if (role == "toolResult") add(fields.string("toolName").orEmpty())
            for (block in blocks) {
                if (block.string("type") == "text") add(block.string("text").orEmpty())
                else add("[image:${block.string("mimeType")}:${block.string("data").orEmpty().length}]")
            }
        }.joinToString("\n")
    }
}

/** Each registration owns its cache. The prefix can end inside a message or separator. */
internal class FauxUsage {
    private val prompts = mutableMapOf<String, String>()
    private val lock = Mutex()

    suspend fun estimate(request: ModelRequest, reply: Message): JsonObject {
        val prompt = request.messages.joinToString("\n\n") { "${it.role}:${it.render()}" }
        val total = tokens(prompt.length)
        val output = tokens(reply.render().length)
        val session = request.sessionId
        val cached = !session.isNullOrEmpty() && request.options.string("cacheRetention") != "none"
        val previous = if (cached) lock.withLock { prompts.put(session, prompt) } else null
        var prefix = 0
        if (previous != null) {
            val limit = minOf(previous.length, prompt.length)
            while (prefix < limit && previous[prefix] == prompt[prefix]) prefix++
        }
        val read = tokens(prefix)
        return buildJsonObject {
            put("input", if (cached) 0 else total)
            put("output", output)
            put("cacheRead", read)
            put("cacheWrite", if (cached) total - read else 0)
            put("totalTokens", total + output)
            put("cost", emptyUsage().getValue("cost"))
        }
    }
}
