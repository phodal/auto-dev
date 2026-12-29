package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.coding.compaction.CompactionSettings
import cc.unitmesh.autodev.coding.compaction.DEFAULT_COMPACTION_SETTINGS
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val CONTEXT_WINDOW_ENV = "AUTODEV3_CONTEXT_WINDOW"
internal const val RESERVE_TOKENS_ENV = "AUTODEV3_RESERVE_TOKENS"
internal const val KEEP_RECENT_TOKENS_ENV = "AUTODEV3_KEEP_RECENT_TOKENS"

internal data class CompactionLimits(
    val contextWindow: Int? = null,
    val reserveTokens: Int = DEFAULT_COMPACTION_SETTINGS.reserveTokens,
    val keepRecentTokens: Int = DEFAULT_COMPACTION_SETTINGS.keepRecentTokens,
)

internal fun parseContextWindow(raw: String): Int = parseTokenCount(raw, minimum = 1)

internal fun parseReserveTokens(raw: String): Int = parseTokenCount(raw, minimum = 0)

internal fun parseKeepRecentTokens(raw: String): Int = parseTokenCount(raw, minimum = 0)

internal fun optionalWindow(source: Map<String, String>): Int? =
    source[CONTEXT_WINDOW_ENV]?.trim()?.takeIf { it.isNotEmpty() }?.let(::parseContextWindow)

internal fun optionalReserve(source: Map<String, String>): Int? =
    source[RESERVE_TOKENS_ENV]?.trim()?.takeIf { it.isNotEmpty() }?.let(::parseReserveTokens)

internal fun optionalKeep(source: Map<String, String>): Int? =
    source[KEEP_RECENT_TOKENS_ENV]?.trim()?.takeIf { it.isNotEmpty() }?.let(::parseKeepRecentTokens)

internal fun Model.declaredWindow(): Int? =
    fields.string("contextWindow")?.toIntOrNull()?.takeIf { it > 0 }

internal fun Model.withContextWindow(window: Int): Model =
    Model(JsonObject(fields + ("contextWindow" to JsonPrimitive(window))))

/** CLI flags override isolated config. Never invent a window when none was declared. */
internal fun Arguments.resolveLimits(model: Model, configured: CompactionLimits = CompactionLimits()): CompactionLimits =
    CompactionLimits(
        contextWindow = contextWindow ?: configured.contextWindow ?: model.declaredWindow(),
        reserveTokens = reserveTokens ?: configured.reserveTokens,
        keepRecentTokens = keepRecentTokens ?: configured.keepRecentTokens,
    )

private fun parseTokenCount(raw: String, minimum: Int): Int {
    val text = raw.trim()
    require(text.isNotEmpty() && text.all { it.isDigit() }) { label("invalidCompaction") }
    val value = text.toIntOrNull()
    require(value != null && value >= minimum) { label("invalidCompaction") }
    return value
}

internal fun CompactionLimits.settings(): CompactionSettings? = contextWindow?.let {
    CompactionSettings(reserveTokens = reserveTokens, keepRecentTokens = keepRecentTokens)
}
