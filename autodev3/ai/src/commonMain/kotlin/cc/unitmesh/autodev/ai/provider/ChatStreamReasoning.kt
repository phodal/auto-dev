package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.objects
import kotlinx.serialization.json.*

/** Keep replay metadata off visible deltas. Only the finished block carries the serialized signature. */
internal class ChatStreamReasoning(private val provider: String) {
    private val details = mutableListOf<JsonObject>()
    private var latestField: String? = null
    private var opaque: String? = null
    private var initialSignature: String? = null
    var text = ""
        private set

    val present get() = initialSignature != null

    fun read(delta: JsonObject): String? {
        val key = chatReasoningFields.firstOrNull { !delta.chatString(it).isNullOrEmpty() }
        if (key != null) latestField = chatReasoningField(provider, key)
        delta.chatString("reasoning_opaque")?.takeIf { it.isNotEmpty() }?.let { opaque = it }
        for (item in delta.objects("reasoning_details")) parseReasoningDetail(item, delta = true)?.let(::append)
        if (!present && (key != null || opaque != null || details.isNotEmpty())) initialSignature = latestField.orEmpty()
        return key?.let { delta.chatString(it) }
    }

    fun block(piece: String = "", final: Boolean = false): JsonObject {
        if (piece.isNotEmpty()) text += piece
        val state = opaque
        val signature = when {
            !final -> initialSignature
            details.isNotEmpty() -> encodeThinkingSignature(ChatSignature.Details(JsonArray(details)))
            state != null -> encodeThinkingSignature(ChatSignature.Opaque(state, latestField))
            else -> initialSignature
        }
        return buildJsonObject {
            put("type", "thinking")
            put("thinking", text)
            put("thinkingSignature", signature)
        }
    }

    private fun append(item: JsonObject) {
        val last = details.lastOrNull()
        val key = when (item.chatString("type")) {
            "reasoning.text" -> "text"
            "reasoning.summary" -> "summary"
            else -> null
        }
        if (key == null || last == null || last["type"] != item["type"] ||
            ("index" in last && "index" in item && last["index"] != item["index"])
        ) {
            details.add(item)
            return
        }
        val merged = last.toMutableMap()
        merged[key] = JsonPrimitive(last.chatString(key).orEmpty() + item.chatString(key).orEmpty())
        if (key == "text" && last.chatString("signature").isNullOrEmpty()) {
            item.chatString("signature")?.takeIf { it.isNotEmpty() }?.let { merged["signature"] = JsonPrimitive(it) }
        }
        if (last.chatString("id") == null) item["id"]?.let { merged["id"] = it }
        if (last.chatString("format").isNullOrEmpty()) item["format"]?.let { merged["format"] = it }
        if ("index" !in last) item["index"]?.let { merged["index"] = it }
        details[details.lastIndex] = JsonObject(merged)
    }
}
