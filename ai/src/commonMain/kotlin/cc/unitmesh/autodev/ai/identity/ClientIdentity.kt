package cc.unitmesh.autodev.ai.identity

import cc.unitmesh.autodev.ai.string
import kotlinx.serialization.json.*

val PI_ATTRIBUTION = buildJsonObject {
    put("name", "pi")
    put("url", "https://pi.dev")
    putJsonArray("categories") { add("cli-agent") }
}

private val identityFields = listOf("userAgent", "attribution", "version", "client")

// Share precedence and the allowlist while preserving nested references in both representations.
internal inline fun <S : Any, R : Any> mergeIdentityFields(
    sources: Array<out S?>, result: R, copyField: R.(S, String) -> Unit,
): R? {
    if (sources.all { it == null }) return null
    for (source in sources) {
        if (source == null) continue
        for (field in identityFields) result.copyField(source, field)
    }
    return result
}

/** A missing key inherits its value. JsonNull explicitly clears an inherited attribution. */
fun mergeClientIdentity(vararg sources: JsonObject?): JsonObject? =
    mergeIdentityFields(sources, mutableMapOf<String, JsonElement>()) { source, field ->
        source[field]?.let { put(field, it) }
    }?.let(::JsonObject)

/** The compatibility caller supplies its own version. Native requests keep the host product. */
data class PiUserAgent(val version: String, val runtime: String = "browser") {
    init { require(version.isNotBlank()) }
}

fun getClientVersion(identity: JsonObject? = null, pi: PiUserAgent? = null): String =
    identity?.string("version") ?: pi?.version ?: "3"

fun formatUserAgent(identity: JsonObject? = null, pi: PiUserAgent? = null): String =
    userAgent(identity, pi, includeClient = true)

private fun userAgent(identity: JsonObject?, pi: PiUserAgent?, includeClient: Boolean): String {
    (identity?.get("userAgent") as? JsonObject)?.string("custom")?.let { return it }
    val short = identity?.string("userAgent") == "short"
    val version = getClientVersion(identity, pi)
    if (pi == null) return if (short) "AutoDev" else "AutoDev/$version"
    val product = if (short) "pi" else "pi/$version (${pi.runtime})"
    val client = identity?.string("client") ?: "pi-ai"
    return if (includeClient && client.isNotEmpty()) "$product $client" else product
}

// Only accept unambiguous ASCII HTTP authorities on hosts without a platform URL parser.
private val httpAuthority = Regex("""^https?://([^/?#\\]+)""", RegexOption.IGNORE_CASE)
private val dnsName = Regex("""[A-Za-z0-9_-]+(?:\.[A-Za-z0-9_-]+)*""")

private fun hostname(url: String): String? {
    val authority = httpAuthority.find(url.trim())?.groupValues?.get(1) ?: return null
    val address = authority.substringAfterLast('@')
    val port = address.substringAfter(':', "")
    if (port.isNotEmpty() && (port.any { it !in '0'..'9' } || port.toIntOrNull() !in 0..65535)) return null
    return address.substringBefore(':').takeIf { dnsName.matches(it) }?.lowercase()
}

class ClientIdentityTarget internal constructor(val provider: String, val baseUrl: String, host: String?) {
    constructor(provider: String, baseUrl: String) : this(provider, baseUrl, hostname(baseUrl))

    internal val firstParty = host == "pi.dev" || host?.endsWith(".pi.dev") == true
    // OpenRouter also accepts legacy base URLs that do not parse as URLs.
    internal val openRouter = provider == "openrouter" || "openrouter.ai" in baseUrl
    internal val nvidia = provider == "nvidia" || host == "integrate.api.nvidia.com"
    internal val openCode = provider == "opencode" || provider == "opencode-go" || host == "opencode.ai"
}

fun getAttributionHeaders(target: ClientIdentityTarget, identity: JsonObject? = null): Map<String, String> {
    val attribution = identity?.get("attribution") as? JsonObject ?: return emptyMap()
    val name = attribution.string("name") ?: return emptyMap()
    return when {
        target.openRouter -> buildMap {
            attribution.string("url")?.let { put("HTTP-Referer", it) }
            put("X-OpenRouter-Title", name)
            val categories = attribution["categories"] as? JsonArray
            if (!categories.isNullOrEmpty()) {
                put("X-OpenRouter-Categories", categories.joinToString(",") { it.jsonPrimitive.content })
            }
        }
        target.nvidia -> mapOf("X-BILLING-INVOKE-ORIGIN" to name.replaceFirstChar { it.uppercase() })
        target.openCode -> mapOf("x-opencode-client" to name)
        else -> emptyMap()
    }
}

fun getOpenCodeSessionHeaders(target: ClientIdentityTarget, sessionId: String?): Map<String, String>? =
    if (target.openCode && !sessionId.isNullOrEmpty()) mapOf("x-opencode-session" to sessionId) else null

/** Apply below configured headers, normalizing names at the transport boundary. */
fun getIdentityHeaders(
    target: ClientIdentityTarget,
    identity: JsonObject? = null,
    pi: PiUserAgent? = null,
): Map<String, String> = buildMap {
    put("User-Agent", userAgent(identity, pi, target.firstParty))
    putAll(getAttributionHeaders(target, identity))
}
