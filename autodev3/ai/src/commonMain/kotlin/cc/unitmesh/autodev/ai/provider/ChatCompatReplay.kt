package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.serialization.json.*

// Only projected, same-model blocks may carry replay signatures.
private fun replay(thinking: List<JsonObject>, calls: List<ToolCall>): ChatSignature? {
    val firstWithText = thinking.indexOfFirst { !it.string("thinking").isNullOrBlank() }
    var field: ChatSignature.Field? = null
    var opaque: ChatSignature.Opaque? = null
    for ((index, block) in thinking.withIndex()) {
        when (val signature = decodeThinkingSignature(block.chatString("thinkingSignature"))) {
            is ChatSignature.Details -> return signature
            is ChatSignature.Opaque -> opaque = signature
            is ChatSignature.Field -> if (index == firstWithText) field = signature
            null -> Unit
        }
    }
    val legacy = calls.mapNotNull { decodeLegacyToolCallReasoningDetail(it.fields.chatString("thoughtSignature")) }
    if (legacy.isNotEmpty()) return ChatSignature.Details(JsonArray(legacy))
    return opaque ?: field
}

internal fun Message.chatAssistant(model: Model, compat: JsonObject, grammar: Map<String, String>): JsonObject? {
    val blocks = fields.objects("content")
    val text = blocks.filter { it.string("type") == "text" }.mapNotNull {
        it.string("text")?.takeIf(String::isNotBlank)?.responsesText()
    }
    val thinking = blocks.filter { it.string("type") == "thinking" }
    val thoughts = thinking.mapNotNull { it.string("thinking")?.takeIf(String::isNotBlank)?.responsesText() }
    val asText = thoughts.isNotEmpty() && compat.chatFlag("requiresThinkingAsText")
    val calls = this.calls
    if (text.isEmpty() && calls.isEmpty() && !asText) return null
    val signature = replay(thinking, calls)
    return buildJsonObject {
        put("role", "assistant")
        when {
            asText -> putJsonArray("content") {
                add(textBlock(thoughts.joinToString("\n\n")))
                text.forEach { add(textBlock(it)) }
            }
            text.isNotEmpty() -> put("content", text.joinToString(""))
            compat.chatFlag("requiresAssistantAfterToolResult") ||
                compat.chatFlag("requiresNonNullAssistantContent") -> put("content", "")
            else -> put("content", JsonNull)
        }
        if (signature is ChatSignature.Details) put("reasoning_details", signature.details)
        if (signature is ChatSignature.Opaque) put("reasoning_opaque", signature.opaque)
        val field = signature?.field?.takeIf { !asText && thoughts.isNotEmpty() }?.let {
            chatReasoningField(model.provider, it)
        }
        if (field != null) put(field, thoughts.joinToString("\n"))
        if (compat.chatFlag("requiresReasoningContentOnAssistantMessages") && model.fields.chatFlag("reasoning") &&
            field != "reasoning_content"
        ) put("reasoning_content", "")
        if (calls.isNotEmpty()) putJsonArray("tool_calls") {
            for (call in calls) addJsonObject {
                val property = grammar[call.name]
                val type = if (property == null) "function" else "custom"
                put("id", call.id)
                put("type", type)
                putJsonObject(type) {
                    put("name", call.name)
                    if (property == null) put("arguments", call.arguments.toString())
                    else put("input", responsesGrammarInput(call.name, call.arguments, property).responsesText())
                }
            }
        }
    }
}
