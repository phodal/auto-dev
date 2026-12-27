package cc.unitmesh.autodev.ai.estimate

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelRequest
import cc.unitmesh.autodev.ai.string
import kotlinx.serialization.json.*

private const val FIXED_MARGIN = 4096
private const val OUTPUT_THRESHOLD = 32768

fun clampMaxTokensToContext(model: Model, messages: List<Message>, maxTokens: Int): Int {
    val window = model.fields.string("contextWindow")?.toIntOrNull() ?: 0
    if (window <= 0) return maxOf(1, maxTokens)
    val input = estimateContextTokens(messages).tokens
    val remaining = window - input
    if (remaining <= FIXED_MARGIN) return 1
    val margin = maxOf(FIXED_MARGIN, ((input * 15L + 99) / 100).toInt())
    // Relax the proportional margin only for the first 32k of output.
    val room = if (remaining >= OUTPUT_THRESHOLD + margin) remaining - margin
        else minOf(OUTPUT_THRESHOLD, remaining - FIXED_MARGIN)
    return minOf(maxTokens, maxOf(1, room))
}

private val levels = listOf("off", "minimal", "low", "medium", "high", "xhigh", "max")

fun availableThinkingLevels(model: Model): List<String> {
    if (model.fields["reasoning"] != JsonPrimitive(true)) return listOf("off")
    val mapping = model.fields["thinkingLevelMap"] as? JsonObject
    return levels.filter { level ->
        val mapped = mapping?.get(level)
        mapped != JsonNull && (level != "xhigh" && level != "max" || mapped != null)
    }
}

fun effectiveLevel(model: Model, requested: String): String {
    val supported = availableThinkingLevels(model)
    val index = levels.indexOf(requested)
    return supported.firstOrNull { levels.indexOf(it) >= index } ?: supported.lastOrNull() ?: "off"
}

fun resolveSamplingParams(model: Model, thinkingLevel: String, requestParams: JsonObject? = null): JsonObject? {
    val defaults = model.fields["samplingParams"] as? JsonObject
    val overrides = model.fields["samplingParamsByThinkingLevel"] as? JsonObject
    val level = overrides?.get(effectiveLevel(model, thinkingLevel)) as? JsonObject
    if (defaults == null && level == null && requestParams == null) return null
    return JsonObject(defaults.orEmpty() + level.orEmpty() + requestParams.orEmpty())
}

internal val baseOptionKeys = listOf(
    "temperature", "signal", "telemetry", "fetch", "transport", "cacheRetention", "sessionId",
    "disableContinuation", "headers", "identity", "onPayload", "onResponse", "onProviderStreamEvent",
    "timeoutMs", "websocketConnectTimeoutMs", "maxRetries", "maxRetryDelayMs", "metadata", "env",
)

fun buildBaseOptions(
    model: Model,
    messages: List<Message>,
    options: JsonObject = JsonObject(emptyMap()),
    apiKey: String? = null,
    thinkingLevel: String = options.string("reasoning") ?: "off",
    sessionId: String? = null,
): JsonObject = buildJsonObject {
    for (key in baseOptionKeys) options[key]?.let { put(key, it) }
    sessionId?.let { put("sessionId", it) }
    (apiKey?.takeIf { it.isNotEmpty() } ?: options.string("apiKey"))?.let { put("apiKey", it) }
    val sampling = resolveSamplingParams(model, thinkingLevel, options["samplingParams"] as? JsonObject)
    sampling?.let { put("samplingParams", it) }
    // A minimal host model may have no declared output limit.
    val limit = options.string("maxTokens")?.toIntOrNull() ?: model.fields.string("maxTokens")?.toIntOrNull()
    limit?.let { put("maxTokens", clampMaxTokensToContext(model, messages, it)) }
}

fun ModelRequest.buildBaseOptions(apiKey: String? = null): JsonObject =
    buildBaseOptions(model, messages, options, apiKey, thinkingLevel, sessionId)
