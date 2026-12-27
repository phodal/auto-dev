package cc.unitmesh.autodev.ai.projection

import cc.unitmesh.autodev.ai.*
import kotlinx.serialization.json.*

private const val USER_IMAGE = "(image omitted: model does not support images)"
private const val TOOL_IMAGE = "(tool image omitted: model does not support images)"
private const val ERROR_IMAGE = "(image attached after the tool results)"

data class SplitErrorToolResult(
    val content: List<JsonObject>,
    val caption: String,
    val images: List<JsonObject>,
)

/** Send the caption and images after all results if the API rejects images in error results. */
fun splitErrorToolResultImages(message: Message): SplitErrorToolResult? {
    if (message.role != "toolResult" || message.fields["isError"] != JsonPrimitive(true)) return null
    val blocks = message.fields.objects("content")
    val images = blocks.filter { it.string("type") == "image" }
    if (images.isEmpty()) return null
    val id = message.fields.string("toolCallId")
    val name = message.fields.string("toolName")
    val caption = "Images from the error result of tool call $id ($name):"
    return SplitErrorToolResult(replaceImages(blocks, ERROR_IMAGE), caption, images)
}

private fun replaceImages(blocks: List<JsonObject>, note: String): List<JsonObject> = buildList {
    for (block in blocks) {
        if (block.string("type") != "image") add(block)
        else if (lastOrNull()?.string("text") != note) add(textBlock(note))
    }
}

private fun Message.withField(key: String, value: JsonElement) = Message(JsonObject(fields + (key to value)))

private fun Message.prepareContent(vision: Boolean): Message {
    if (fields["content"] == null || content == JsonNull) return withField("content", JsonArray(emptyList()))
    if (vision || content !is JsonArray || (role != "user" && role != "toolResult")) return this
    val blocks = fields.objects("content")
    if (blocks.none { it.string("type") == "image" }) return this
    val note = if (role == "user") USER_IMAGE else TOOL_IMAGE
    return withField("content", JsonArray(replaceImages(blocks, note)))
}

typealias ToolCallIdNormalizer = (id: String, model: Model, source: Message) -> String

private fun Message.projectAssistant(
    target: Model,
    normalize: ToolCallIdNormalizer?,
    ids: MutableMap<String, String>,
): Message {
    if (content !is JsonArray) return this
    val same = fields.string("provider") == target.provider && fields.string("api") == target.api &&
        fields.string("model") == target.id
    val blocks = fields.objects("content").mapNotNull { block ->
        when (block.string("type")) {
            "thinking" -> block.takeIf {
                same && (it["redacted"] == JsonPrimitive(true) || !it.string("thinkingSignature").isNullOrEmpty() ||
                    !it.string("thinking").isNullOrBlank())
            }
            "text" -> if (same) block else textBlock(block.string("text").orEmpty())
            "toolCall" -> {
                val id = block.getValue("id").jsonPrimitive.content
                val mapped = if (same || normalize == null) id else normalize(id, target, this)
                if (mapped != id) ids[id] = mapped else ids.remove(id)
                val replay = if (same || "thoughtSignature" !in block) block else JsonObject(block - "thoughtSignature")
                if (mapped == id) replay else JsonObject(replay + ("id" to JsonPrimitive(mapped)))
            }
            else -> block
        }
    }
    return withField("content", JsonArray(blocks))
}

private fun missingResult(call: ToolCall) = Message(buildJsonObject {
    put("role", "toolResult")
    put("toolCallId", call.id)
    put("toolName", call.name)
    putJsonArray("content") { add(textBlock("No result provided")) }
    put("isError", true)
    put("timestamp", nowMs())
})

/** Project history for a provider request only. Never dispatch calls from this replay. */
fun transformMessages(
    messages: List<Message>,
    model: Model,
    normalizeToolCallId: ToolCallIdNormalizer? = null,
): List<Message> = buildList {
    val vision = (model.fields["input"] as? JsonArray)?.contains(JsonPrimitive("image")) == true
    val ids = mutableMapOf<String, String>()
    var pending = emptyList<ToolCall>()
    val answered = mutableSetOf<String>()
    val held = mutableListOf<Message>()

    fun closeTurn() {
        for (call in pending) if (call.id !in answered) add(missingResult(call))
        pending = emptyList()
        answered.clear()
        addAll(held)
        held.clear()
    }

    for (raw in messages) {
        val message = raw.prepareContent(vision)
        when (message.role) {
            "assistant" -> {
                closeTurn()
                if (message.stopReason == StopReason.ERROR || message.stopReason == StopReason.ABORTED) continue
                val projected = message.projectAssistant(model, normalizeToolCallId, ids)
                pending = projected.calls
                add(projected)
            }
            "toolResult" -> {
                val id = message.fields.string("toolCallId")
                val mapped = id?.let { ids[it] }
                if (id != null) answered.add(mapped ?: id)
                add(if (mapped == null) message else message.withField("toolCallId", JsonPrimitive(mapped)))
            }
            // Keep the batch open across system updates, even if all known calls have results.
            "system" -> if (pending.isEmpty()) add(message) else held.add(message)
            "user" -> {
                closeTurn()
                add(message)
            }
            else -> add(message)
        }
    }
    closeTurn()
}
