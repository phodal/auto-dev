package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.projection.splitErrorToolResultImages
import cc.unitmesh.autodev.ai.projection.transformMessages
import kotlinx.serialization.json.*

private val unsafeCallId = Regex("[^a-zA-Z0-9_-]")
private val efforts = setOf("low", "medium", "high", "xhigh", "max")

private fun image(block: JsonObject) = buildJsonObject {
    put("type", "image")
    putJsonObject("source") {
        put("type", "base64")
        put("media_type", block.getValue("mimeType"))
        put("data", block.getValue("data"))
    }
}

private fun wireMessage(role: String, content: JsonElement) = buildJsonObject {
    put("role", role)
    put("content", content)
}

private fun effortMarker(effort: String) = buildJsonObject {
    put("role", "system")
    putJsonArray("content") {}
    putJsonObject("output_config") { put("effort", effort) }
}

private fun userContent(blocks: List<JsonObject>) = blocks.mapNotNull { block ->
    when (block.string("type")) {
        "image" -> image(block)
        "text" -> block.string("text")?.takeIf { it.isNotBlank() }?.let { textBlock(it.responsesText()) }
        else -> null
    }
}

/** Tool results must immediately follow tool_use. Error images come after the whole batch. */
private fun resultBatch(results: List<Message>): JsonObject {
    val attachments = mutableListOf<JsonObject>()
    val content = buildJsonArray {
        for (message in results) {
            val split = splitErrorToolResultImages(message)
            if (split != null) {
                attachments.add(textBlock(split.caption))
                attachments.addAll(split.images.map(::image))
            }
            val blocks = split?.content ?: message.fields.objects("content")
            addJsonObject {
                put("type", "tool_result")
                put("tool_use_id", message.fields.getValue("toolCallId"))
                put("is_error", message.fields.enabled("isError"))
                if (blocks.none { it.string("type") == "image" }) {
                    put("content", contentText(JsonArray(blocks)).responsesText())
                } else putJsonArray("content") {
                    val parts = userContent(blocks)
                    if (parts.none { it.string("type") == "text" }) add(textBlock("(see attached image)"))
                    parts.forEach(::add)
                }
            }
        }
        attachments.forEach(::add)
    }
    return wireMessage("user", content)
}

internal class AnthropicPrompt(
    private val model: Model,
    history: List<Message>,
    private val compat: JsonObject,
    private val cache: JsonObject?,
    private val effort: String?,
) {
    private val nativeUpdates = compat.enabled("supportsMidConvoSystemMessages")
    private val transcript = if (nativeUpdates) history else Transcript.collapse(history)
    private val initial = transcript.firstOrNull()?.takeIf { it.role == "system" }
    private val initialTools = initial?.fields?.objects("toolsAdded").orEmpty()
    private val active = Transcript.tools(transcript).values.toList()
    val inlineTools = nativeUpdates && compat.enabled("supportsMidConvoToolChanges") && initialTools.isNotEmpty()
    val legacyStreaming = active.isNotEmpty() && !compat.enabled("supportsEagerToolInputStreaming", true)

    private fun cached(block: JsonObject) = if (cache == null) block else JsonObject(block + ("cache_control" to cache))

    fun system(): JsonArray? {
        val prompt = Transcript.systemPrompt(listOfNotNull(initial))
        return if (prompt.isEmpty()) null else JsonArray(listOf(cached(textBlock(prompt.responsesText()))))
    }

    fun tools() = buildJsonArray {
        val definitions = if (inlineTools) initialTools else active
        for ((index, tool) in definitions.withIndex()) {
            val cacheable = index == definitions.lastIndex && compat.enabled("supportsCacheControlOnTools", true)
            add(anthropicTool(tool, compat, if (cacheable) cache else null))
        }
        if (inlineTools) add(deferredPlaceholder)
    }

    private fun updates(message: Message) = buildJsonArray {
        val text = Transcript.renderUpdate(message)
        if (text.isNotEmpty()) add(textBlock(text.responsesText()))
        if (!inlineTools) return@buildJsonArray
        val added = message.fields.objects("toolsAdded")
        for (removed in message.fields.objects("toolsRemoved")) {
            if (added.any { it["name"] == removed["name"] }) continue
            addJsonObject {
                put("type", "tool_removal")
                putJsonObject("tool") {
                    put("type", "tool_reference")
                    put("name", removed.getValue("name"))
                }
            }
        }
        for (tool in added) addJsonObject {
            put("type", "tool_addition")
            putJsonObject("tool") {
                put("type", "tool_definition")
                put("definition", anthropicTool(tool, compat))
            }
        }
    }

    private fun assistant(message: Message) = buildJsonArray {
        for (block in message.fields.objects("content")) {
            when (block.string("type")) {
                "text" -> block.string("text")?.takeIf { it.isNotBlank() }?.let { add(textBlock(it.responsesText())) }
                "thinking" -> {
                    val signature = block.string("thinkingSignature")?.takeIf { it.isNotBlank() }
                    val text = block.string("thinking").orEmpty().responsesText()
                    when {
                        block.enabled("redacted") -> addJsonObject {
                            put("type", "redacted_thinking")
                            put("data", requireNotNull(signature))
                        }
                        signature == null && text.isBlank() -> continue
                        signature == null && !compat.enabled("allowEmptySignature") -> add(textBlock(text))
                        else -> addJsonObject {
                            put("type", "thinking")
                            put("thinking", text)
                            put("signature", signature.orEmpty())
                        }
                    }
                }
                "toolCall" -> addJsonObject {
                    put("type", "tool_use")
                    put("id", block.getValue("id"))
                    put("name", block.getValue("name"))
                    put("input", block["arguments"] ?: JsonObject(emptyMap()))
                }
            }
        }
    }

    fun messages(): JsonArray {
        val projected = transformMessages(transcript, model) { id, _, _ -> id.take(64).replace(unsafeCallId, "_") }
        val output = mutableListOf<JsonObject>()
        val pending = mutableListOf<JsonObject>()
        var index = if (initial == null) 0 else 1
        while (index < projected.size) {
            val message = projected[index++]
            when (message.role) {
                "system" -> {
                    val blocks = updates(message)
                    if (blocks.isNotEmpty()) pending.add(wireMessage("system", blocks))
                }
                "user" -> {
                    val content = if (message.content is JsonPrimitive) {
                        if (message.text.isBlank()) continue
                        JsonPrimitive(message.text.responsesText())
                    } else {
                        val blocks = userContent(message.fields.objects("content"))
                        if (blocks.isEmpty()) continue
                        JsonArray(blocks)
                    }
                    output.add(wireMessage("user", content))
                }
                "assistant" -> {
                    val blocks = assistant(message)
                    if (blocks.isEmpty()) continue
                    output.addAll(pending)
                    pending.clear()
                    val previous = message.fields.string("providerThinkingLevel")
                    if (effort != null && previous != null && previous in efforts &&
                        message.fields.string("provider") == model.provider && message.fields.string("api") == model.api
                    ) output.add(effortMarker(previous))
                    output.add(wireMessage("assistant", blocks))
                }
                "toolResult" -> {
                    val first = index - 1
                    while (projected.getOrNull(index)?.role == "toolResult") index++
                    output.add(resultBatch(projected.subList(first, index)))
                }
            }
        }
        output.addAll(pending)
        val last = output.lastOrNull()
        if (cache != null && last != null && last.string("role") != "assistant") {
            val blocks = last.objects("content").ifEmpty { listOf(textBlock(last.getValue("content").jsonPrimitive.content)) }
            val parts = JsonArray(blocks.dropLast(1) + cached(blocks.last()))
            output[output.lastIndex] = wireMessage(last.getValue("role").jsonPrimitive.content, parts)
        }
        effort?.let { output.add(effortMarker(it)) }
        return JsonArray(output)
    }
}
