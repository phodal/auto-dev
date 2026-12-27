package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.serialization.json.*

internal class ChatStreamMetadata(private val model: Model) {
    private val openRouter = model.provider == "openrouter" || "openrouter.ai" in model.fields.string("baseUrl").orEmpty()
    private var responseId: String? = null
    private var responseModel: String? = null
    private var native: String? = null
    private var rawStop: String? = null
    private var usage = emptyUsage()
    var reason: StopReason? = null
        private set
    var error: String? = null
        private set

    fun read(chunk: JsonObject, choice: JsonObject?) {
        if (responseId == null) responseId = chunk.chatString("id")?.takeIf { it.isNotEmpty() }
        if (responseModel == null) responseModel = chunk.chatString("model")?.takeIf { it.isNotEmpty() && it != model.id }
        val counts = chunk["usage"] as? JsonObject ?: choice?.get("usage") as? JsonObject
        if (counts != null) usage = counts.toUsage(model, openRouter)
        if (choice == null) return
        if (openRouter) choice.chatString("native_finish_reason")?.takeIf { it.isNotEmpty() }?.let { native = it }
        val value = choice.chatText("finish_reason") ?: return
        require(value.isNotBlank())
        if (reason == StopReason.ERROR) return
        val upstream = native?.takeUnless { it == value }
        rawStop = if (upstream == null) value else "$value.$upstream"
        reason = when (value) {
            "stop", "end" -> StopReason.STOP
            "length" -> StopReason.LENGTH
            "tool_calls", "function_call" -> StopReason.TOOL_USE
            else -> {
                error = "Provider finish_reason: $value" + (upstream?.let { " (native_finish_reason: $it)" } ?: "")
                StopReason.ERROR
            }
        }
    }

    fun finish(hasCalls: Boolean, hasContent: Boolean, text: String) {
        if (reason == null) {
            val compat = model.fields["compat"] as? JsonObject
            if (hasContent && compat?.get("supportsFinishReason") == JsonPrimitive(false)) {
                reason = if (hasCalls) StopReason.TOOL_USE else StopReason.STOP
            } else {
                error = "Stream ended without finish_reason"
            }
        }
        if (reason == StopReason.STOP && native.equals("malformed_response", ignoreCase = true) &&
            !hasCalls && text.isBlank()
        ) error = "OpenRouter returned an empty response (native_finish_reason: $native)"
        if (error != null) reason = StopReason.ERROR
    }

    fun write(builder: JsonObjectBuilder) {
        builder.put("usage", usage)
        responseId?.let { builder.put("responseId", it) }
        responseModel?.let { builder.put("responseModel", it) }
        rawStop?.let { builder.put("rawStopReason", it) }
    }
}

private fun JsonObject.toUsage(model: Model, openRouter: Boolean): JsonObject {
    val details = get("prompt_tokens_details") as? JsonObject
    val read = details?.string("cached_tokens")?.toLongOrNull()
        ?: string("prompt_cache_hit_tokens")?.toLongOrNull() ?: string("cached_tokens")?.toLongOrNull() ?: 0L
    val write = details?.string("cache_write_tokens")?.toLongOrNull() ?: 0L
    val input = ((string("prompt_tokens")?.toLongOrNull() ?: 0L) - read - write).coerceAtLeast(0)
    val output = string("completion_tokens")?.toLongOrNull() ?: 0L
    val completion = get("completion_tokens_details") as? JsonObject
    val reasoning = completion?.string("reasoning_tokens")?.toLongOrNull()?.takeUnless { it == 0L }
        ?: string("reasoning_tokens")?.toLongOrNull() ?: 0L
    return model.usage(
        input, output, read, write, reasoning,
        reportedTotal = if (openRouter) reportedCost() else null,
    )
}
