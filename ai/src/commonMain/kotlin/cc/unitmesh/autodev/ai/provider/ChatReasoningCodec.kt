package cc.unitmesh.autodev.ai.provider

import kotlinx.serialization.json.*

internal val chatReasoningFields = listOf("reasoning_content", "reasoning", "reasoning_text")

internal fun chatReasoningField(provider: String, field: String): String =
    if (provider == "opencode-go" && field == "reasoning") "reasoning_content" else field

internal fun JsonObject.chatString(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** The three formats persisted in a Chat Completions thinking block. */
internal sealed interface ChatSignature {
    val field: String? get() = null

    data class Field(override val field: String) : ChatSignature
    data class Details(val details: JsonArray) : ChatSignature
    data class Opaque(val opaque: String, override val field: String? = null) : ChatSignature
}

internal fun decodeThinkingSignature(signature: String?): ChatSignature? = when {
    signature == null -> null
    signature in chatReasoningFields -> ChatSignature.Field(signature)
    signature.startsWith('[') -> detailsSignature(parseSignature(signature))
    signature.startsWith('{') -> (parseSignature(signature) as? JsonObject)?.opaqueSignature("reasoning_opaque")
    else -> null
}

internal fun encodeThinkingSignature(signature: ChatSignature): String = when (signature) {
    is ChatSignature.Field -> signature.field
    is ChatSignature.Details -> signature.details.toString()
    is ChatSignature.Opaque -> buildJsonObject {
        signature.field?.let { put("field", it) }
        put("reasoning_opaque", signature.opaque)
    }.toString()
}

// JsonElement can retain unquoted tokens verbatim, including in provider-specific extensions.
private val jsonLiteral = Regex("""true|false|null|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")

private fun validLiterals(value: JsonElement): Boolean = when (value) {
    is JsonPrimitive -> value.isString || jsonLiteral.matches(value.content)
    is JsonArray -> value.all(::validLiterals)
    is JsonObject -> value.values.all(::validLiterals)
}

private fun parseSignature(text: String): JsonElement? = try {
    Json.parseToJsonElement(text).takeIf(::validLiterals)
} catch (_: IllegalArgumentException) {
    null
}

internal fun JsonObject.opaqueSignature(key: String): ChatSignature.Opaque? {
    val opaque = chatString(key)?.takeIf { it.isNotEmpty() } ?: return null
    val field = chatString("field")
    if ("field" in this && field !in chatReasoningFields) return null
    return ChatSignature.Opaque(opaque, field)
}

internal fun detailsSignature(value: JsonElement?): ChatSignature.Details? {
    if (value !is JsonArray || value.isEmpty() || value.any { parseReasoningDetail(it) == null }) return null
    return ChatSignature.Details(value)
}

internal fun decodeLegacyToolCallReasoningDetail(thoughtSignature: String?): JsonObject? {
    if (thoughtSignature == null || !thoughtSignature.startsWith('{')) return null
    return parseReasoningDetail(parseSignature(thoughtSignature))?.takeIf {
        it.chatString("type") == "reasoning.encrypted" &&
            !it.chatString("id").isNullOrEmpty() && !it.chatString("data").isNullOrEmpty()
    }
}

/** Only a stream delta may supply a signature before or after its text. */
internal fun parseReasoningDetail(value: JsonElement?, delta: Boolean = false): JsonObject? {
    if (value !is JsonObject) return null
    fun nullableString(key: String) = key !in value || value[key] == JsonNull || value.chatString(key) != null
    if (!nullableString("id") || ("format" in value && value.chatString("format") == null)) return null
    value["index"]?.let { if (it !is JsonPrimitive || it.isString || it.doubleOrNull?.isFinite() != true) return null }
    return when (value.chatString("type")) {
        "reasoning.summary" -> value.takeIf { it.chatString("summary") != null }
        "reasoning.encrypted" -> value.takeIf { it.chatString("data") != null }
        "reasoning.text" -> when {
            !nullableString("signature") -> null
            value.chatString("text") != null -> value
            delta && nullableString("text") && !value.chatString("signature").isNullOrEmpty() ->
                JsonObject(value + ("text" to JsonPrimitive("")))
            else -> null
        }
        else -> null
    }
}
