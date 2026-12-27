package cc.unitmesh.autodev.coding.settings

import kotlinx.serialization.json.*
import kotlin.math.floor

val settingsDefaults: JsonObject
    get() = parseSettings(defaultsJson)

private const val defaultsJson = """
{
  "transport":"auto","sessionShareDestination":"auto","steeringMode":"one-at-a-time","followUpMode":"one-at-a-time",
  "compaction":{"enabled":true,"reserveTokens":16384,"keepRecentTokens":20000},
  "branchSummary":{"reserveTokens":16384,"skipPrompt":false},
  "retry":{"enabled":true,"maxRetries":3,"baseDelayMs":2000,"maxAgentDelayMs":60000,"provider":{"maxRetryDelayMs":60000}},
  "hideThinkingBlock":false,"quietStartup":false,"defaultProjectTrust":"ask","collapseChangelog":false,
  "enableAnalytics":false,"enableSkillCommands":true,
  "terminal":{"showImages":true,"imageWidthCells":60,"clearOnShrink":false,"showTerminalProgress":false},
  "images":{"autoResize":true,"blockImages":false},
  "doubleEscapeAction":"tree","treeFilterMode":"default","editorPaddingX":0,"outputPad":1,"autocompleteMaxVisible":5,
  "markdown":{"codeBlockIndent":"  ","mermaid":"streaming","showLinkUrls":false},
  "warnings":{"anthropicExtraUsage":true},
  "notices":{"cacheMisses":false,"cacheWarming":false,"compactionCosts":false,"reasoningDrops":false},
  "codemode":{"mode":"on","inlineBudget":0},"cacheWarming":"idle","tuiMode":"fullscreen",
  "fullscreenExitOutput":"transcript","fullscreenScrollbar":"auto","fullscreenCopyOnSelect":true,
  "fullscreenWheelScrollLines":"auto"
}
"""

val defaultToolNames: List<String> get() = listOf("read", "bash", "edit", "write")
val cacheWarmingModes: List<String> get() = listOf("off", "streaming", "idle")

fun isToolModifier(entry: String?): Boolean =
    entry != null && (entry.startsWith('+') || entry.startsWith('-'))

fun getToolListError(entries: List<String>): String? {
    val modifiers = entries.filter(::isToolModifier)
    if (modifiers.isEmpty()) return null
    if (modifiers.size != entries.size) return "tool names cannot be mixed with +name or -name entries"
    return modifiers.firstOrNull { '*' in it }?.let { "+name and -name entries take exact tool names, not patterns: $it" }
}

fun applyToolModifiers(base: List<String>, entries: List<String>): List<String> {
    val result = base.toMutableList()
    entries.filter(::isToolModifier).forEach { entry ->
        val name = entry.drop(1)
        if (entry.startsWith('-')) result.remove(name)
        else if (name.isNotEmpty() && name !in result) result.add(name)
    }
    return result
}

fun SettingsManager.getDefaultTools(): List<String>? {
    val raw = effective()["defaultTools"] ?: return null
    val entries = (raw as? JsonArray).orEmpty().mapNotNull { it.stringValue() }
    val plain = entries.filterNot(::isToolModifier)
    return applyToolModifiers(if (entries.isEmpty() || plain.isNotEmpty()) plain else defaultToolNames, entries)
}

private val defaultCompaction = settingsDefaults.getValue("compaction") as JsonObject

fun SettingsManager.getCompactionEnabled(): Boolean =
    ((effective()["compaction"] as? JsonObject)?.get("enabled")).booleanValue() ?: true

fun SettingsManager.getCompactionSettings(provider: String? = null, modelId: String? = null): JsonObject =
    buildJsonObject {
        put("enabled", getCompactionEnabled())
        for (key in listOf("reserveTokens", "keepRecentTokens")) {
            put(key, getCompactionTokenSetting(key, provider, modelId))
        }
    }

internal fun SettingsManager.getCompactionTokenSetting(key: String, provider: String?, modelId: String?): JsonElement {
    val settings = effective()["compaction"] as? JsonObject ?: emptySettings
    val fallback = tokenCount(settings[key], "compaction.$key") ?: defaultCompaction.getValue(key)
    val modelKey = if (provider != null && modelId != null) "$provider/$modelId" else null
    val override = modelKey?.let { (settings["modelOverrides"] as? JsonObject)?.get(it) } ?: return fallback
    val overridePath = "compaction.modelOverrides[\"$modelKey\"]"
    require(override is JsonObject) {
        "Invalid $overridePath setting: ${override.settingText()}. Expected an object."
    }
    return tokenCount(override[key], "$overridePath.$key") ?: fallback
}

// Settings diagnostics use JavaScript String(value), including Array.join semantics.
private fun JsonElement.settingText(): String = when (this) {
    is JsonObject -> "[object Object]"
    is JsonArray -> joinToString(",") { if (it == JsonNull) "" else it.settingText() }
    is JsonPrimitive -> if (isString) content else doubleOrNull?.settingText() ?: content
}

// JVM and Native may switch to scientific notation earlier than JavaScript.
private fun Double.settingText(): String {
    if (this == 0.0) return "0"
    if (this < 0) return "-" + (-this).settingText()
    val text = toString()
    val marker = text.indexOf('e', ignoreCase = true)
    if (marker < 0) return text.removeSuffix(".0")
    val mantissa = text.take(marker).removeSuffix(".0")
    val exponent = text.substring(marker + 1).toInt()
    if (exponent < -6) return "${mantissa}e$exponent"
    if (exponent >= 21) return "${mantissa}e+$exponent"
    val digits = mantissa.replace(".", "")
    val point = exponent + 1
    if (point <= 0) return "0." + "0".repeat(-point) + digits
    if (point >= digits.length) return digits.padEnd(point, '0')
    return digits.take(point) + "." + digits.drop(point)
}

private fun tokenCount(value: JsonElement?, path: String): JsonElement? {
    if (value == null) return null
    val number = value.numberValue()
    require(number != null && number in 0.0..9007199254740991.0 && number == floor(number)) {
        "Invalid $path setting: ${value.settingText()}. Expected a non-negative safe integer."
    }
    return value
}

fun SettingsManager.getTimeoutMs(key: String, fallback: Double? = null): Double? {
    val value = effective()[key] ?: return fallback
    val text = value.stringValue()?.trim()
    if (text.equals("disabled", ignoreCase = true)) return 0.0
    val number = value.numberValue() ?: text?.toDoubleOrNull()
    require(number != null && number.isFinite() && number >= 0) { "Invalid $key setting: ${value.settingText()}" }
    return floor(number)
}

fun SettingsManager.getDefaultProjectTrust(): String =
    getGlobalSettings()["defaultProjectTrust"].stringValue()?.takeIf { it == "always" || it == "never" } ?: "ask"

fun SettingsManager.getCacheWarmingMode(): String =
    getGlobalSettings()["cacheWarming"].stringValue()?.takeIf { it in cacheWarmingModes } ?: "idle"
