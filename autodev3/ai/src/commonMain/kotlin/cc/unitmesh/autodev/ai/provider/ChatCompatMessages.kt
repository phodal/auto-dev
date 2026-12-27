package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.projection.transformMessages
import kotlinx.serialization.json.*

internal class ChatPrompt(
    private val model: Model,
    messages: List<Message>,
    private val compat: JsonObject,
) {
    private val midSystem = compat.chatFlag("supportsMidConvoSystemMessages")
    val history = if (midSystem) messages else Transcript.collapse(messages)
    private val support = if (midSystem && compat.chatFlag("supportsMidConvoToolAdditions")) {
        ToolHistorySupport.ADDITIONS
    } else ToolHistorySupport.NONE
    private val projection = Transcript.projectTools(history, support)
    private val grammar = if (!compat.chatFlag("supportsOpenAIGrammarTools")) emptyMap() else history
        .filter { it.role == "system" }.flatMap { it.fields.objects("toolsAdded") }
        .associateBy { requireNotNull(it.string("name")) }
        .mapNotNull { (name, tool) -> tool.responsesGrammar()?.let { name to it.property } }.toMap()

    val tools get() = convertTools(projection.requestTools)

    private fun convertTools(declarations: List<JsonObject>): List<JsonObject> = declarations.map { tool ->
        val format = if (compat.chatFlag("supportsOpenAIGrammarTools")) tool.responsesGrammar() else null
        val type = if (format == null) "function" else "custom"
        buildJsonObject {
            put("type", type)
            putJsonObject(type) {
                put("name", requireNotNull(tool.string("name")))
                put("description", requireNotNull(tool.string("description")))
                if (format != null) putJsonObject("format") {
                    put("type", "grammar")
                    putJsonObject("grammar") {
                        put("syntax", format.syntax)
                        put("definition", format.definition)
                    }
                } else {
                    val supported = compat.chatFlag("supportsStrictMode")
                    val strict = tool.responsesStrict(supported)
                    put("parameters", strict ?: tool.getValue("parameters"))
                    if (supported) put("strict", strict != null)
                }
            }
        }
    }

    fun messages(compactText: Boolean = false): List<JsonObject> = buildList {
        val instructions = if (model.fields.chatFlag("reasoning") && compat.chatFlag("supportsDeveloperRole")) {
            "developer"
        } else "system"
        val bridge = compat.chatFlag("requiresAssistantAfterToolResult")
        val batch = mutableListOf<JsonObject>()
        fun flush(nextRole: String?) {
            if (lastOrNull()?.string("role") != "tool") return
            if (bridge && (batch.isNotEmpty() || nextRole == "user")) {
                add(chatMessage("assistant", JsonPrimitive("I have processed the tool results.")))
            }
            if (batch.isNotEmpty()) {
                add(chatMessage("user", JsonArray(listOf(textBlock("Attached image(s) from tool result:")) + batch)))
                batch.clear()
            }
        }

        var systemIndex = 0
        val projected = transformMessages(history, model) { id, target, _ -> normalizeId(id, target.provider) }
        for ((index, message) in projected.withIndex()) {
            if (message.role != "toolResult") flush(message.role)
            when (message.role) {
                "system" -> {
                    val added = message.fields.objects("toolsAdded")
                    if (systemIndex++ >= projection.foldedSystemMessages && added.isNotEmpty()) add(buildJsonObject {
                        put("role", "system")
                        put("tools", JsonArray(convertTools(added)))
                    })
                    val text = if (index == 0) Transcript.systemPrompt(listOf(message)) else Transcript.renderUpdate(message)
                    if (text.isNotEmpty()) add(chatMessage(instructions, JsonPrimitive(text.responsesText())))
                }
                "user" -> userContent(message, compactText)?.let { add(chatMessage("user", it)) }
                "assistant" -> message.chatAssistant(model, compat, grammar)?.let { add(it) }
                "toolResult" -> {
                    val images = message.fields.objects("content").filter { it.string("type") == "image" }
                    batch.addAll(images.map(::imagePart))
                    add(buildJsonObject {
                        put("role", "tool")
                        put("tool_call_id", requireNotNull(message.fields.string("toolCallId")))
                        if (compat.chatFlag("requiresToolResultName")) {
                            message.fields.string("toolName")?.takeIf { it.isNotEmpty() }?.let { put("name", it) }
                        }
                        put("content", message.text.responsesText().ifBlank {
                            if (images.isEmpty()) "(no tool output)" else "(see attached image)"
                        })
                    })
                }
            }
        }
        flush(null)
    }
}

private fun chatMessage(role: String, content: JsonElement) = buildJsonObject {
    put("role", role)
    put("content", content)
}

private fun userContent(message: Message, compact: Boolean): JsonElement? {
    if (message.content is JsonPrimitive) return JsonPrimitive(message.text.responsesText())
    val parts = message.fields.objects("content").mapNotNull { block ->
        when (block.string("type")) {
            "text" -> block.string("text")?.takeIf { it.isNotEmpty() }?.let { textBlock(it.responsesText()) }
            "image" -> imagePart(block)
            else -> null
        }
    }
    if (parts.isEmpty()) return null
    // Message.user wraps even a simple string in a single text block.
    if (compact) parts.singleOrNull()?.get("text")?.let { return it }
    return JsonArray(parts)
}

private fun imagePart(block: JsonObject) = buildJsonObject {
    val mime = requireNotNull(block.string("mimeType"))
    val data = requireNotNull(block.string("data"))
    put("type", "image_url")
    putJsonObject("image_url") { put("url", "data:$mime;base64,$data") }
}

private fun normalizeId(id: String, provider: String): String {
    if ('|' !in id) return if (provider == "openai") id.take(40) else id
    fun clean(value: String) = value.map {
        if (it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-') it else '_'
    }.joinToString("")
    val call = clean(id.substringBefore('|'))
    val item = clean(id.substringAfter('|'))
    val combined = if (item.isEmpty()) call else "${call}_$item"
    if (combined.length <= 40) return combined

    val hash = providerShortHash(id).take(8)
    return call.take(39 - hash.length) + "_" + hash
}
