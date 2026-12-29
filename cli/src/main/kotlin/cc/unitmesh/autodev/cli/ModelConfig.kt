package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.provider.ModelProtocol
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

private const val MAX_CONFIG_BYTES = 64 * 1024
private val configKeys = setOf(
    "AUTODEV3_MODEL", "AUTODEV3_BASE_URL", "AUTODEV3_API", "AUTODEV3_API_KEY",
    "AUTODEV3_ACCOUNT_ID", "DEEPSEEK_API_KEY",
    CONTEXT_WINDOW_ENV, RESERVE_TOKENS_ENV, KEEP_RECENT_TOKENS_ENV,
)

// Read an explicit, self-contained configuration. No shell expansion or implicit cwd lookup.
// In particular, a file that selects another endpoint must never inherit an ambient API key.
private fun readConfig(path: Path): Map<String, String> = try {
    require(Files.isRegularFile(path, NOFOLLOW_LINKS))
    val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(MAX_CONFIG_BYTES + 1) }
    require(bytes.size <= MAX_CONFIG_BYTES)
    buildMap {
        for (line in bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF").lineSequence()) {
            val pair = line.trim().removePrefix("export ").trimStart()
            if (pair.isEmpty() || pair.startsWith('#')) continue
            require('=' in pair)
            val key = pair.substringBefore('=').trim()
            if (key !in configKeys) continue
            require(key !in this)
            val raw = pair.substringAfter('=').trim()
            val value = when (raw.firstOrNull()) {
                '\'', '"' -> {
                    require(raw.length >= 2 && raw.last() == raw.first())
                    raw.substring(1, raw.lastIndex)
                }
                else -> raw
            }
            require(value.none { it.isISOControl() })
            put(key, value)
        }
    }
} catch (_: Exception) {
    // Neither parser diagnostics nor stack traces should echo a line from a secret file.
    throw IllegalArgumentException(label("invalidConfig"))
}

internal class ModelConfig(val model: Model, val options: JsonObject, val limits: CompactionLimits)

internal fun modelConfig(env: Map<String, String>, file: Path? = null): ModelConfig {
    val source = if (file == null) env else readConfig(file)
    val id = source["AUTODEV3_MODEL"]?.trim()
    val url = source["AUTODEV3_BASE_URL"]?.trim()
    require(!id.isNullOrBlank() && !url.isNullOrBlank()) { label("missingModel") }
    val api = source["AUTODEV3_API"]?.trim() ?: ModelProtocol.CHAT.api
    val protocol = requireNotNull(ModelProtocol.find(api)) { label("invalidApi") }
    val uri = runCatching { URI(url) }.getOrNull()
    require(uri != null && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null && uri.rawQuery == null &&
        uri.rawFragment == null && (uri.scheme == "https" || (uri.scheme == "http" &&
        uri.host in setOf("127.0.0.1", "localhost", "[::1]")))) { label("endpoint") }

    val deepSeek = protocol == ModelProtocol.CHAT && uri.scheme == "https" &&
        uri.host.equals("api.deepseek.com", ignoreCase = true) && uri.port in setOf(-1, 443) &&
        uri.rawPath.trimEnd('/') in setOf("", "/v1")
    val key = source["AUTODEV3_API_KEY"]?.takeIf { it.isNotBlank() }
        ?: if (deepSeek) source["DEEPSEEK_API_KEY"]?.takeIf { it.isNotBlank() } else null
    require(!deepSeek || key != null) { label("missingDeepSeekToken") }
    require(!protocol.requiresToken || key != null) { label("missingToken") }

    val limits = CompactionLimits(
        contextWindow = optionalWindow(source),
        reserveTokens = optionalReserve(source) ?: CompactionLimits().reserveTokens,
        keepRecentTokens = optionalKeep(source) ?: CompactionLimits().keepRecentTokens,
    )
    val model = Model(buildJsonObject {
        put("id", id)
        put("provider", if (deepSeek) "deepseek" else protocol.provider)
        put("api", api)
        put("baseUrl", url)
        if (deepSeek) put("reasoning", true)
        limits.contextWindow?.let { put("contextWindow", it) }
    })
    val options = buildJsonObject {
        key?.let { put("apiKey", it) }
        if (protocol == ModelProtocol.CODEX) {
            source["AUTODEV3_ACCOUNT_ID"]?.trim()?.takeIf { it.isNotEmpty() }?.let { put("accountId", it) }
        }
    }
    return ModelConfig(model, options, limits)
}
