package cc.unitmesh.autodev.ai.projection

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.string
import kotlinx.serialization.json.JsonObject

private val overflowPatterns = listOf(
    "prompt (?:is )?too long",
    "prompt exceeds max length",
    "(?:^|[^a-z0-9_])request_too_large(?![a-z0-9_])",
    """decoded body exceeds \d+ bytes""",
    "input is too long for requested model",
    "exceeds the context window",
    """exceeds (?:the )?(?:model'?s )?maximum context length(?: of [\d,]+ tokens?|\s*\([\d,]+\))""",
    "context window exceeded",
    "input token count.*exceeds the maximum",
    """maximum prompt length is \d+""",
    "reduce the length of the messages",
    """maximum context length is \d+ tokens""",
    """exceeds (?:the )?maximum allowed input length of [\d,]+ tokens?""",
    """input \(\d+ tokens\) is longer than the model'?s context length \(\d+ tokens\)""",
    """exceeds the limit of \d+""",
    "exceeds the available context size",
    "greater than the context length",
    "context window exceeds limit",
    "exceeded model token limit",
    """too large for model with \d+ maximum context length""",
    """prompt has [\d,]+ tokens?, but the configured context size is [\d,]+ tokens?""",
    "model_context_window_exceeded",
    "prompt too long; exceeded (?:max )?context length",
    "range of input length should be",
    "context[_ ]length[_ ]exceeded",
    "too many tokens",
    "token limit exceeded",
    """^(?:[\w -]+ API error \(413\):|413(?:\s|:|$))""",
).map { Regex(it, RegexOption.IGNORE_CASE) }

private val bodyless = Regex("""^4(?:00|13)\s*(?:status code)?\s*\(no body\)""", RegexOption.IGNORE_CASE)
private val excluded = Regex(
    "^(?:Throttling error|Service unavailable):|rate limit|too many requests",
    RegexOption.IGNORE_CASE,
)

fun getOverflowPatterns(): List<Regex> = overflowPatterns.toList()

private fun Message.tokens(key: String): Long? =
    (fields["usage"] as? JsonObject)?.string(key)?.toLongOrNull()

fun isContextOverflow(message: Message, contextWindow: Int? = null): Boolean {
    if (message.stopReason == StopReason.ERROR) {
        val error = message.fields.string("errorMessage") ?: return false
        if (excluded.containsMatchIn(error)) return false
        return overflowPatterns.any { it.containsMatchIn(error) } ||
            (message.fields.string("provider") == "cerebras" && bodyless.containsMatchIn(error))
    }
    if (contextWindow == null || contextWindow <= 0) return false
    // Only input and cache reads count towards these two provider signals.
    val input = (message.tokens("input") ?: 0L) + (message.tokens("cacheRead") ?: 0L)
    return when (message.stopReason) {
        StopReason.STOP -> input > contextWindow
        StopReason.LENGTH -> message.tokens("output") == 0L && input >= contextWindow * 0.99
        else -> false
    }
}

/** Use the requested output limit before any context-based clamping. */
fun isRecoverableLength(message: Message, desiredMaxOutput: Int): Boolean =
    message.stopReason == StopReason.LENGTH && desiredMaxOutput > 0 &&
        message.tokens("output")?.let { it < desiredMaxOutput } == true
