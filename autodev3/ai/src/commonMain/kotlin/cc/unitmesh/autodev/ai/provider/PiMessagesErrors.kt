package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

private val sensitive = Regex(
    """authorization|bearer\s|basic\s|api[-_ ]?key|password|cookie|secret|token\s*[:=]|sk-|://|[a-z0-9+/=_-]{40}""",
    RegexOption.IGNORE_CASE
)

// Only short, structured gateway messages can reach the transcript. Never include raw HTTP bodies or URLs.
internal fun ModelRequest.safePiDetail(value: String?): String? {
    if (value.isNullOrBlank() || value.length > 512 || value.any { it < ' ' } || sensitive.containsMatchIn(value)) return null
    val key = options.string("apiKey")
    if (!key.isNullOrBlank() && key in value) return null
    for (header in (options["headers"] as? JsonObject).orEmpty().values) {
        val token = (header as? JsonPrimitive)?.contentOrNull?.substringAfterLast(' ')
        if (!token.isNullOrBlank() && token in value) return null
    }
    return value
}

private suspend fun Flow<ByteArray>.gatewayError(): JsonObject? = withTimeoutOrNull(1_000) {
    val buffer = ByteArray(16 * 1024)
    var size = 0
    val oversized = firstOrNull { chunk ->
        if (chunk.size > buffer.size - size) true else {
            chunk.copyInto(buffer, size)
            size += chunk.size
            false
        }
    }
    if (oversized != null || size == 0) return@withTimeoutOrNull null
    try {
        val root = Json.parseToJsonElement(buffer.decodeToString(0, size)) as? JsonObject
        root?.get("error") as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal suspend fun ModelRequest.piHttpFailure(status: Int, body: Flow<ByteArray>): Message {
    val error = if (status in 400..599) body.gatewayError() else null
    val code = safePiDetail(error?.string("code"))
    val detail = safePiDetail(error?.string("message"))
    val message = buildString {
        append("Pi Messages HTTP $status")
        if (detail != null) append(": $detail")
        if (code != null) append(" ($code)")
    }
    val diagnostic = buildJsonObject {
        put("type", "pi_messages_response_failure")
        put("timestamp", nowMs())
        putJsonObject("error") {
            put("name", "PiMessagesResponseError")
            put("message", message)
            code?.let { put("code", it) }
        }
        putJsonObject("details") {
            put("version", 1)
            put("status", status)
            put("provider", model.provider)
            put("model", model.id)
        }
    }
    val failure = Message.assistant(model, emptyList(), StopReason.ERROR, error = message)
    return Message(JsonObject(failure.fields + ("diagnostics" to JsonArray(listOf(diagnostic)))))
}
