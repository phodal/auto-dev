package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.projection.transformMessages
import kotlinx.serialization.json.*

internal class ResponsesPrompt(val input: JsonArray, val tools: JsonArray, val effortBaseline: String?)

internal fun JsonObject.responsesToolSupport(): ToolHistorySupport = when {
    enabled("supportsMidConvoSystemMessages") && enabled("supportsAdditionalTools") -> ToolHistorySupport.CHANGES
    enabled("supportsToolSearch") -> ToolHistorySupport.ADDITIONS
    else -> ToolHistorySupport.NONE
}

/** Keep changes to tool availability at the same system-message boundary as in the original conversation. */
internal fun responsesPrompt(
    model: Model,
    messages: List<Message>,
    options: JsonObject,
    grammarProperties: Map<String, String>,
    allowedProviders: Set<String> = setOf("openai", "openai-codex", "opencode"),
): ResponsesPrompt {
    val history = if (options.enabled("supportsMidConvoSystemMessages")) messages else Transcript.collapse(messages)
    val support = options.responsesToolSupport()
    val projection = Transcript.projectTools(history, support)
    val toolOptions = options["toolOptions"] as? JsonObject ?: JsonObject(emptyMap())
    val compat = model.fields["compat"] as? JsonObject
    val developer = model.fields.enabled("reasoning") && compat?.enabled("supportsDeveloperRole", true) != false
    val role = if (developer) "developer" else "system"
    val input = mutableListOf<JsonObject>()
    val unavailable = linkedSetOf<String>()
    var declared = false
    var baseline: String? = null
    var previous: String? = null
    val updateEffort = options.string("configurationUpdateEffort")

    fun effort(level: String) {
        if (options.string("effortBaseline") == "initial") {
            if (level == previous) return
            previous = level
            if (baseline == null) {
                baseline = level
                return
            }
        }
        input += buildJsonObject {
            put("type", "configuration_update")
            putJsonObject("reasoning") { put("effort", level) }
        }
    }

    fun instruction(text: String) {
        if (text.isNotEmpty()) input += buildJsonObject {
            put("role", role)
            put("content", text.responsesText())
        }
    }

    fun updateTools(system: Message, index: Int): String? {
        val additions = system.fields.objects("toolsAdded")
        val names = additions.map { it.getValue("name").jsonPrimitive.content }
        unavailable.removeAll(names.toSet())
        if (names.isNotEmpty() && support == ToolHistorySupport.CHANGES) {
            if (declared) instruction(buildString {
                append("This is an incremental tools update. Previously declared tools remain available unless explicitly ")
                append("marked unavailable. A tool declared again here is available again, and its latest definition ")
                append("replaces the earlier one.")
                if (unavailable.isNotEmpty()) append("\nStill unavailable: ${unavailable.joinToString()}.")
            })
            declared = true
            input += buildJsonObject {
                put("type", "additional_tools")
                put("role", "developer")
                put("tools", responsesTools(additions, toolOptions))
            }
        } else if (names.isNotEmpty() && support == ToolHistorySupport.ADDITIONS) {
            val id = "pi_tool_load_" + providerShortHash("system:$index:" + names.joinToString(","))
            for (call in listOf(true, false)) input += buildJsonObject {
                put("type", if (call) "tool_search_call" else "tool_search_output")
                put("call_id", id)
                put("execution", "client")
                put("status", "completed")
                if (call) putJsonObject("arguments") {
                    put("query", names.joinToString(" "))
                    put("limit", names.size)
                } else put("tools", responsesTools(additions, toolOptions, deferred = true))
            }
        }
        val removed = system.fields.objects("toolsRemoved").mapNotNull { it.string("name") }.filterNot { it in names }
        if (removed.isEmpty()) return null
        unavailable.addAll(removed)
        return "The following tools are no longer available. Do not call them:\n" +
            removed.joinToString("\n") { "- $it" }
    }

    val projected = transformMessages(history, model) { id, target, source ->
        val call = id.substringBefore('|')
        val item = id.substringAfter('|', "").substringBefore('|')
        when {
            target.provider !in allowedProviders || '|' !in id -> id.normalizedId()
            !source.sameApi(target) -> "${call.normalizedId()}|fc_${providerShortHash(item)}"
            else -> {
                val name = item.normalizedId()
                val normalized = if (name.startsWith("fc_")) name else "fc_$name".normalizedId()
                "${call.normalizedId()}|$normalized"
            }
        }
    }
    var index = 0
    var systemIndex = 0
    for ((position, message) in projected.withIndex()) {
        val leading = position == 0 && message.role == "system"
        val fields = message.fields
        when (message.role) {
            "system" -> {
                val anchored = systemIndex++ >= projection.foldedSystemMessages
                val text = if (leading) Transcript.systemPrompt(listOf(message)) else Transcript.renderUpdate(message)
                val removed = if (anchored) updateTools(message, index) else null
                instruction(listOfNotNull(text.takeIf { it.isNotEmpty() }, removed).joinToString("\n\n"))
            }
            "user" -> {
                val content = fields.string("content")?.let { listOf(inputText(it)) }
                    ?: fields.objects("content").mapNotNull { part ->
                        when (part.string("type")) {
                            "image" -> inputImage(part)
                            "text" -> inputText(part.string("text").orEmpty())
                            else -> null
                        }
                    }
                if (content.isEmpty()) continue
                input += buildJsonObject { put("role", "user"); put("content", JsonArray(content)) }
            }
            "assistant" -> {
                val same = message.sameApi(model) && fields.string("model") == model.id
                val output = message.replay(model, same, index, grammarProperties)
                if (output.isEmpty()) continue
                if (updateEffort != null && same) fields.string("providerThinkingLevel")?.let(::effort)
                input += output
            }
            "toolResult" -> input += buildJsonObject {
                val custom = fields.string("toolName") in grammarProperties
                put("type", if (custom) "custom_tool_call_output" else "function_call_output")
                put("call_id", fields.getValue("toolCallId").jsonPrimitive.content.substringBefore('|'))
                val images = fields.objects("content").filter { it.string("type") == "image" }
                val text = message.text
                // Pi checks ECMAScript trim() before sanitizing the selected text.
                val hasText = text.any { it in '\u001C'..'\u001F' || (it != '\uFEFF' && !it.isWhitespace()) }
                if (images.isEmpty()) put("output", if (hasText) text.responsesText() else "(no tool output)")
                else putJsonArray("output") {
                    if (hasText) add(inputText(text))
                    images.forEach { add(inputImage(it)) }
                }
            }
        }
        if (!leading) index++
    }
    updateEffort?.let(::effort)
    return ResponsesPrompt(JsonArray(input), responsesTools(projection.requestTools, toolOptions), baseline)
}

private fun Message.sameApi(model: Model) =
    fields.string("provider") == model.provider && fields.string("api") == model.api

private fun Message.replay(
    model: Model, same: Boolean, index: Int, grammarProperties: Map<String, String>,
): List<JsonObject> = buildList {
    var textIndex = 0
    for (block in fields.objects("content")) when (block.string("type")) {
        "thinking" -> if (same) block.string("thinkingSignature")?.let {
            val reasoning = Json.parseToJsonElement(it).jsonObject
            require(reasoning.string("type") == "reasoning")
            add(reasoning)
        }
        "text" -> add(buildJsonObject {
            val raw = block.string("textSignature")
            val signature = raw?.takeIf { it.startsWith('{') }?.let {
                runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull()
            }?.takeIf { it["v"] == JsonPrimitive(1) && it.string("id") != null }
            val fallback = if (textIndex == 0) "msg_pi_$index" else "msg_pi_${index}_$textIndex"
            textIndex++
            val id = (signature?.string("id") ?: raw).orEmpty().ifEmpty { fallback }
            put("type", "message")
            put("role", "assistant")
            put("status", "completed")
            put("id", if (id.length > 64) "msg_${providerShortHash(id)}" else id)
            signature?.string("phase")?.takeIf { it == "commentary" || it == "final_answer" }?.let { put("phase", it) }
            putJsonArray("content") {
                addJsonObject {
                    put("type", "output_text")
                    put("text", block.string("text").orEmpty().responsesText())
                    putJsonArray("annotations") {}
                }
            }
        })
        "toolCall" -> add(buildJsonObject {
            val call = ToolCall(block)
            val property = grammarProperties[call.name]
            val itemId = call.id.substringAfter('|', "").substringBefore('|')
            val prefix = if (property == null) "fc_" else "ctc_"
            put("type", if (property == null) "function_call" else "custom_tool_call")
            if ((same || !sameApi(model)) && itemId.startsWith(prefix)) put("id", itemId)
            put("call_id", call.id.substringBefore('|'))
            put("name", call.name)
            put("status", "completed")
            if (same) block["namespace"]?.let { put("namespace", it) }
            if (property == null) put("arguments", call.arguments.toString())
            else put("input", responsesGrammarInput(call.name, call.arguments, property).responsesText())
        })
    }
}

private fun inputText(text: String) = buildJsonObject {
    put("type", "input_text")
    put("text", text.responsesText())
}

private fun inputImage(image: JsonObject) = buildJsonObject {
    put("type", "input_image")
    put("detail", "auto")
    val mime = requireNotNull(image.string("mimeType"))
    val data = requireNotNull(image.string("data"))
    put("image_url", "data:$mime;base64,$data")
}

private fun String.normalizedId(): String =
    take(64).map { if (it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-') it else '_' }
        .joinToString("").trimEnd('_')
