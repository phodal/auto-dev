package cc.unitmesh.autodev.platform

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

internal const val SECRET_PLACEHOLDER_PREFIX = "{{secret:"
internal const val SECRET_PLACEHOLDER_SUFFIX = "}}"

private val placeholderPattern = Regex("""\{\{secret:([A-Za-z0-9._:-]+)\}\}""")
private val redirectStatuses = setOf(301, 302, 303, 307, 308)
private val credentialHeaderNames = setOf(
    "authorization", "proxy-authorization", "x-api-key", "api-key", "webhook-signature", "cookie",
)
private const val PLACEHOLDER_DUMMY = "secretplaceholder"

/**
 * Outbound credential proxy. Agents and tools only see `{{secret:id}}` placeholders.
 * Real values are loaded from the AES-GCM secret store and injected for one hop when the
 * destination host is on the secret `allowed_hosts` list.
 */
class EgressProxy(
    private val service: PlatformService,
    private val http: HttpFetch,
) {
    private val liveSecrets = ConcurrentHashMap<String, MutableSet<String>>()

    suspend fun get(agent: Record, url: String, headers: Map<String, String> = emptyMap(), compiled: CompiledAgentConfig? = null): Pair<Int, String> =
        request(agent, "GET", url, headers, null, compiled).let { it.status to it.body }

    suspend fun postJson(
        agent: Record,
        url: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
        compiled: CompiledAgentConfig? = null,
    ): Pair<Int, String> = request(
        agent, "POST", url, headers + ("Content-Type" to "application/json"), body, compiled,
    ).let { it.status to it.body }

    suspend fun request(
        agent: Record,
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        compiled: CompiledAgentConfig? = null,
        allowPrivate: Boolean = service.allowPrivateNetwork,
    ): HttpExchange {
        var currentUrl = url
        var currentMethod = method
        var currentHeaders = headers
        var currentBody = body
        var boundHost: String? = null
        val injected = mutableListOf<InjectedSecret>()
        repeat(6) { hop ->
            // Validate host, allowlist, and SSRF on a placeholder-safe URL before substituting secrets.
            val inspectUrl = inspectableHttpUrl(currentUrl)
            rejectDisallowedHost(agent, compiled, inspectUrl)
            UrlPolicy.checkPublicHttp(inspectUrl, allowPrivate)
            val host = hostOf(inspectUrl)
            if (boundHost != null && host != boundHost) {
                val sanitized = sanitizeCrossHost(currentUrl, currentHeaders, currentBody, host, injected)
                currentUrl = sanitized.url
                currentHeaders = sanitized.headers
                currentBody = sanitized.body
            }
            val injection = inject(agent, currentUrl, currentHeaders, currentBody)
            if (injection.secrets.isNotEmpty()) {
                if (boundHost == null) boundHost = host
                if (host != boundHost) {
                    throw PlatformException(403, "Redirect must not carry an injected credential to a different host")
                }
                injected += injection.credentials
                remember(agent.id, injection.secrets)
            }
            val sendHeaders = injection.headers
            val sendUrl = injection.url
            val sendBody = injection.body
            if (injected.isNotEmpty() && hostOutsideAllowlist(host, injected) && requestContainsSecrets(sendUrl, sendHeaders, sendBody, injected)) {
                throw PlatformException(403, "Injected secret must not be sent to a host outside the allowlist")
            }
            val carriesSecret = injected.isNotEmpty() && (
                injection.secrets.isNotEmpty() || requestContainsSecrets(sendUrl, sendHeaders, sendBody, injected) ||
                    sendHeaders.keys.any { it.lowercase() in credentialHeaderNames }
                )
            if (carriesSecret) rejectCleartextSecretTransport(sendUrl, allowPrivate)
            val response = http.exchange(
                currentMethod, sendUrl, sendHeaders, sendBody, allowPrivate,
                credentialsInUrl = carriesSecret,
            )
            val redacted = response.copy(body = redact(agent, response.body, injected.map { it.value }))
            if (response.status !in redirectStatuses) return redacted
            val location = response.header("location") ?: return redacted
            val next = resolveRedirect(sendUrl, location)
            val nextHost = hostOf(next)
            currentUrl = next
            currentHeaders = if (nextHost != host) stripCredentials(currentHeaders) else currentHeaders
            if (nextHost != host && injected.isNotEmpty()) {
                val sanitized = sanitizeCrossHost(currentUrl, currentHeaders, currentBody, nextHost, injected)
                currentUrl = sanitized.url
                currentHeaders = sanitized.headers
                currentBody = sanitized.body
            }
            if (response.status == 303 || ((response.status == 301 || response.status == 302) && currentMethod != "GET" && currentMethod != "HEAD")) {
                currentMethod = "GET"
                currentBody = null
            }
            if (hop == 5) throw PlatformException(502, "Too many redirects")
        }
        throw PlatformException(502, "Too many redirects")
    }

    private fun sanitizeCrossHost(
        url: String,
        headers: Map<String, String>,
        body: String?,
        host: String,
        injected: List<InjectedSecret>,
    ): SanitizedRequest {
        val secrets = injected.flatMap { it.forms }.distinct()
        val strippedUrl = url.withoutInjectedSecrets(secrets, replacement = "redacted")
        val strippedHeaders = stripCredentials(headers).mapValues { (_, value) -> value.withoutInjectedSecrets(secrets) }
        val strippedBody = body?.withoutInjectedSecrets(secrets)
        try {
            URI(strippedUrl)
        } catch (_: Exception) {
            throw PlatformException(403, "Redirect must not carry an injected credential to a different host")
        }
        if (requestContainsSecrets(strippedUrl, strippedHeaders, strippedBody, injected)) {
            throw PlatformException(403, "Redirect must not carry an injected credential to a different host")
        }
        if (hostOutsideAllowlist(host, injected) && requestContainsSecrets(url, headers, body, injected) &&
            requestContainsSecrets(strippedUrl, strippedHeaders, strippedBody, injected)
        ) {
            throw PlatformException(403, "Injected secret must not be sent to a host outside the allowlist")
        }
        return SanitizedRequest(strippedUrl, strippedHeaders, strippedBody)
    }

    private fun hostOutsideAllowlist(host: String, injected: List<InjectedSecret>): Boolean =
        injected.any { credential -> credential.allowedHosts.none { it.equals(host, ignoreCase = true) } }

    private fun requestContainsSecrets(
        url: String,
        headers: Map<String, String>,
        body: String?,
        injected: List<InjectedSecret>,
    ): Boolean {
        val secrets = injected.flatMap { it.forms }
        fun hits(text: String?): Boolean {
            if (text.isNullOrEmpty()) return false
            val decoded = percentDecode(text, plusAsSpace = false)
            val formDecoded = percentDecode(text, plusAsSpace = true)
            return secrets.any { secret ->
                secret.isNotEmpty() && (
                    text.contains(secret) || decoded.contains(secret) || formDecoded.contains(secret) ||
                        containsEncodedSecret(text, secret)
                    )
            }
        }
        return hits(url) || headers.values.any(::hits) || hits(body)
    }

    fun redact(agent: Record, text: String, extra: Collection<String> = emptyList()): String {
        var redacted = text
        val values = (liveSecrets[agent.id].orEmpty() + extra + orgSecretValues(agent.orgId)).filter { it.length >= 4 }.distinct()
            .sortedByDescending { it.length }
        values.forEach { secret ->
            redacted = redactSecret(redacted, secret, "[redacted]")
        }
        return redacted
    }

    fun redactJson(agent: Record, payload: JsonObject): JsonObject =
        platformJson.parseToJsonElement(redact(agent, payload.toString())).let { it as JsonObject }

    private fun inject(
        agent: Record,
        url: String,
        headers: Map<String, String>,
        body: String?,
    ): InjectedRequest {
        val inspectUrl = inspectableHttpUrl(url)
        val ids = linkedSetOf<String>()
        fun collect(text: String?) {
            if (text.isNullOrBlank()) return
            ids += collectSecretIds(text)
        }
        collect(url)
        headers.values.forEach(::collect)
        collect(body)
        if (ids.isEmpty()) return InjectedRequest(url, headers, body, emptyList())
        val host = hostOf(inspectUrl)
        val resolved = ids.associateWith { secretId -> resolveSecret(agent, secretId, host) }
        val replacements = resolved.mapValues { it.value.value }
        fun replacePlain(text: String): String {
            var next = text
            replacements.forEach { (id, value) ->
                placeholderForms(id).forEach { form -> next = next.replace(form, value, ignoreCase = form != placeholder(id)) }
            }
            rejectLeftoverPlaceholders(next)
            return next
        }
        val injectedUrl = injectUrlPlaceholders(url, replacements)
        if (hostOf(injectedUrl) != host) {
            throw PlatformException(400, "Secret placeholders must not change the destination host")
        }
        val credentials = resolved.values.flatMap { resolvedSecret ->
            val token = oauthToken(resolvedSecret.raw)
            listOfNotNull(resolvedSecret.value, token).distinct().map { value ->
                InjectedSecret(value, resolvedSecret.allowedHosts)
            }
        }
        return InjectedRequest(
            url = injectedUrl,
            headers = headers.mapValues { replacePlain(it.value) },
            body = body?.let(::replacePlain),
            secrets = credentials.map { it.value }.distinct(),
            credentials = credentials,
        )
    }

    private fun resolveSecret(agent: Record, secretId: String, host: String): ResolvedSecret {
        val secret = service.store.get("secret", secretId) ?: throw PlatformException(404, "Secret not found")
        if (secret.orgId != agent.orgId) throw PlatformException(404, "Secret not found")
        if (!service.granted(agent.projectId!!, "secret", secretId)) {
            throw PlatformException(403, "Secret is not granted to this project")
        }
        val allowed = allowedHosts(secret.data)
        if (allowed.isEmpty() || allowed.none { it.equals(host, ignoreCase = true) }) {
            throw PlatformException(403, "Host is not on the secret allowlist")
        }
        val raw = service.secretValue(agent.orgId!!, secretId)
        return ResolvedSecret(raw = raw, value = oauthToken(raw) ?: raw, allowedHosts = allowed)
    }

    private fun rejectDisallowedHost(agent: Record, compiled: CompiledAgentConfig?, url: String) {
        val allowed = compiled?.allowedHosts.orEmpty()
        if (allowed.isEmpty()) return
        val host = hostOf(url)
        if (allowed.none { it.equals(host, ignoreCase = true) }) {
            throw PlatformException(403, "Host is not on the allowlist")
        }
    }

    private fun remember(agentId: String, secrets: Collection<String>) {
        liveSecrets.computeIfAbsent(agentId) { ConcurrentHashMap.newKeySet() }.addAll(secrets.filter { it.length >= 4 })
    }

    private fun orgSecretValues(orgId: String?): List<String> {
        if (orgId == null) return emptyList()
        return service.store.list("secret", orgId).mapNotNull { record ->
            runCatching { service.secretValue(orgId, record.id) }.getOrNull()
        }.flatMap { raw -> listOfNotNull(raw, oauthToken(raw)) }
    }

    private data class InjectedRequest(
        val url: String,
        val headers: Map<String, String>,
        val body: String?,
        val secrets: List<String>,
        val credentials: List<InjectedSecret> = emptyList(),
    )

    private data class ResolvedSecret(
        val raw: String,
        val value: String,
        val allowedHosts: List<String>,
    )

    private data class SanitizedRequest(
        val url: String,
        val headers: Map<String, String>,
        val body: String?,
    )
}

private data class InjectedSecret(
    val value: String,
    val allowedHosts: List<String>,
) {
    val forms: List<String> = listOf(value, encodeUrlComponent(value), formEncode(value)).distinct()
}

internal fun placeholder(secretId: String) = "$SECRET_PLACEHOLDER_PREFIX$secretId$SECRET_PLACEHOLDER_SUFFIX"

internal fun allowedHosts(data: JsonObject): List<String> {
    val raw = data["allowed_hosts"]
    return when (raw) {
        is JsonArray -> raw.mapNotNull { (it as? JsonPrimitive)?.content?.trim()?.takeIf(String::isNotEmpty) }
        is JsonPrimitive -> raw.content.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        else -> emptyList()
    }
}

internal fun parseAllowedHosts(body: JsonObject): List<String> = allowedHosts(body)

/**
 * Return a URI-safe URL for host, allowlist, and SSRF checks. Placeholders may appear only
 * in the path or query; they are replaced with a dummy token so Java URI parsing succeeds.
 */
internal fun inspectableHttpUrl(url: String): String {
    val split = splitHttpUrl(url)
    if (collectSecretIds(split.scheme).isNotEmpty() ||
        collectSecretIds(split.authority).isNotEmpty() ||
        collectSecretIds(split.fragment.orEmpty()).isNotEmpty()
    ) {
        throw PlatformException(400, "Secret placeholders may only appear in the URL path or query")
    }
    return split.rebuild(
        path = dummyReplacePlaceholders(split.path),
        query = split.query?.let(::dummyReplacePlaceholders),
        fragment = split.fragment,
    )
}

internal fun collectSecretIds(text: String): Set<String> {
    val ids = linkedSetOf<String>()
    var current = text
    repeat(4) {
        placeholderPattern.findAll(current).forEach { ids += it.groupValues[1] }
        val decoded = percentDecode(current)
        if (decoded == current) return ids
        current = decoded
    }
    placeholderPattern.findAll(current).forEach { ids += it.groupValues[1] }
    return ids
}

private fun dummyReplacePlaceholders(text: String): String {
    var next = text
    collectSecretIds(text).forEach { id ->
        placeholderForms(id).forEach { form -> next = next.replace(form, PLACEHOLDER_DUMMY, ignoreCase = form != placeholder(id)) }
    }
    rejectLeftoverPlaceholders(next)
    return next
}

private fun injectUrlPlaceholders(url: String, replacements: Map<String, String>): String {
    if (replacements.isEmpty()) return url
    val split = splitHttpUrl(url)
    fun injectPart(part: String): String {
        var next = part
        replacements.forEach { (id, value) ->
            val encoded = encodeUrlComponent(value)
            placeholderForms(id).forEach { form -> next = next.replace(form, encoded, ignoreCase = form != placeholder(id)) }
        }
        rejectLeftoverPlaceholders(next)
        return next
    }
    return split.rebuild(
        path = injectPart(split.path),
        query = split.query?.let(::injectPart),
        fragment = split.fragment,
    )
}

private fun rejectLeftoverPlaceholders(text: String) {
    if (collectSecretIds(text).isNotEmpty()) {
        throw PlatformException(400, "Secret placeholder could not be injected")
    }
}

private fun placeholderForms(id: String): List<String> {
    val literal = placeholder(id)
    val forms = linkedSetOf(literal, percentEncodeAll(literal, uppercase = true), percentEncodeAll(literal, uppercase = false))
    val open = listOf("{", "%7B", "%7b")
    val close = listOf("}", "%7D", "%7d")
    val colon = listOf(":", "%3A", "%3a")
    for (left in open) {
        for (right in close) {
            for (sep in colon) {
                forms += "$left$left" + "secret" + sep + id + "$right$right"
            }
        }
    }
    return forms.toList()
}

private fun percentEncodeAll(text: String, uppercase: Boolean): String = buildString {
    text.forEach { ch ->
        val hex = "%02x".format(ch.code)
        append('%').append(if (uppercase) hex.uppercase() else hex)
    }
}

internal fun percentDecode(text: String, plusAsSpace: Boolean = false): String {
    val out = StringBuilder(text.length)
    val bytes = java.io.ByteArrayOutputStream()
    fun flushBytes() {
        if (bytes.size() == 0) return
        out.append(bytes.toByteArray().toString(StandardCharsets.UTF_8))
        bytes.reset()
    }
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        if (ch == '%' && i + 2 < text.length) {
            val value = text.substring(i + 1, i + 3).toIntOrNull(16)
            if (value != null) {
                bytes.write(value)
                i += 3
                continue
            }
        }
        flushBytes()
        out.append(if (plusAsSpace && ch == '+') ' ' else ch)
        i++
    }
    flushBytes()
    return out.toString()
}

internal fun encodeUrlComponent(value: String): String =
    URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

internal fun formEncode(value: String): String =
    URLEncoder.encode(value, StandardCharsets.UTF_8)

private data class SplitHttpUrl(
    val scheme: String,
    val authority: String,
    val path: String,
    val query: String?,
    val fragment: String?,
) {
    fun rebuild(path: String = this.path, query: String? = this.query, fragment: String? = this.fragment): String = buildString {
        append(scheme).append("://").append(authority).append(path)
        if (query != null) append('?').append(query)
        if (fragment != null) append('#').append(fragment)
    }
}

private fun splitHttpUrl(url: String): SplitHttpUrl {
    val schemeSep = url.indexOf("://")
    if (schemeSep <= 0) throw PlatformException(400, "Only HTTP(S) URLs are allowed")
    val scheme = url.substring(0, schemeSep)
    val rest = url.substring(schemeSep + 3)
    val fragmentIdx = rest.indexOf('#')
    val withoutFragment = if (fragmentIdx >= 0) rest.substring(0, fragmentIdx) else rest
    val fragment = if (fragmentIdx >= 0) rest.substring(fragmentIdx + 1) else null
    val queryIdx = withoutFragment.indexOf('?')
    val authorityAndPath = if (queryIdx >= 0) withoutFragment.substring(0, queryIdx) else withoutFragment
    val query = if (queryIdx >= 0) withoutFragment.substring(queryIdx + 1) else null
    val pathIdx = authorityAndPath.indexOf('/')
    val authority = if (pathIdx >= 0) authorityAndPath.substring(0, pathIdx) else authorityAndPath
    val path = if (pathIdx >= 0) authorityAndPath.substring(pathIdx) else ""
    if (authority.isBlank()) throw PlatformException(400, "URL host is required")
    return SplitHttpUrl(scheme, authority, path, query, fragment)
}

private fun hostOf(url: String): String {
    val inspect = if (collectSecretIds(url).isEmpty()) url else inspectableHttpUrl(url)
    return URI(inspect).host?.lowercase() ?: throw PlatformException(400, "URL host is required")
}

private fun resolveRedirect(current: String, location: String): String {
    val base = if (collectSecretIds(current).isEmpty()) current else inspectableHttpUrl(current)
    val resolved = URI(base).resolve(location)
    return resolved.toString()
}

private fun stripCredentials(headers: Map<String, String>): Map<String, String> =
    headers.filterKeys { it.lowercase() !in credentialHeaderNames }

private fun oauthToken(raw: String): String? =
    runCatching { platformJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()?.str("access_token")

private fun String.withoutInjectedSecrets(secrets: Collection<String>, replacement: String = "[redacted]"): String {
    var next = this
    secrets.filter { it.isNotEmpty() }.forEach { secret ->
        next = redactSecret(next, secret, replacement)
    }
    return next
}

internal fun redactSecret(text: String, secret: String, replacement: String): String {
    if (secret.isEmpty() || text.isEmpty()) return text
    // Replace the raw secret first so a literal `%25` in the credential cannot be
    // consumed as one percent-encoded `%` byte before the remaining characters match.
    val literal = text.replace(secret, replacement)
    val secretBytes = secret.toByteArray(StandardCharsets.UTF_8)
    var next = replaceSecretMatches(literal, secretBytes, replacement, plusAsSpace = false)
    next = replaceSecretMatches(next, secretBytes, replacement, plusAsSpace = true)
    return next
}

internal fun containsEncodedSecret(text: String, secret: String): Boolean {
    if (secret.isEmpty() || text.isEmpty()) return false
    val secretBytes = secret.toByteArray(StandardCharsets.UTF_8)
    return containsSecretMatch(text, secretBytes, plusAsSpace = false) ||
        containsSecretMatch(text, secretBytes, plusAsSpace = true)
}

/**
 * Linear scan over UTF-8 secret bytes. Each byte may appear as a raw character,
 * a case-insensitive `%XX` escape, or, when [plusAsSpace] is set, `+` for space.
 * Literal `+` still matches a plus byte. When `%25` can be either a literal `%25`
 * or an encoded `%`, both paths stay reachable. No regex is built from the secret.
 */
private fun replaceSecretMatches(
    text: String,
    secretBytes: ByteArray,
    replacement: String,
    plusAsSpace: Boolean,
): String {
    if (secretBytes.isEmpty()) return text
    val out = StringBuilder(text.length)
    var index = 0
    var copied = 0
    while (index < text.length) {
        val end = matchSecretAt(text, index, secretBytes, plusAsSpace)
        if (end > index) {
            out.append(text, copied, index)
            out.append(replacement)
            index = end
            copied = end
        } else {
            index++
        }
    }
    if (copied == 0) return text
    out.append(text, copied, text.length)
    return out.toString()
}

private fun containsSecretMatch(text: String, secretBytes: ByteArray, plusAsSpace: Boolean): Boolean {
    if (secretBytes.isEmpty()) return false
    var index = 0
    while (index < text.length) {
        if (matchSecretAt(text, index, secretBytes, plusAsSpace) > index) return true
        index++
    }
    return false
}

private fun matchSecretAt(text: String, start: Int, secretBytes: ByteArray, plusAsSpace: Boolean): Int {
    if (start >= text.length || secretBytes.isEmpty()) return -1
    // Reject positions whose first byte cannot start a match before allocating matcher state.
    if (!matchesSecretFirstByte(text, start, secretBytes, plusAsSpace)) return -1
    var current = HashSet<Long>()
    var next = HashSet<Long>()
    current.add(packMatchState(start, 0))
    for (secretIndex in secretBytes.indices) {
        if (current.isEmpty()) return -1
        next.clear()
        val secretByte = secretBytes[secretIndex].toInt() and 0xFF
        for (state in current) {
            val textIndex = unpackMatchIndex(state)
            val consumedUtf8 = unpackMatchConsumed(state)
            if (textIndex >= text.length) continue
            if (consumedUtf8 > 0) {
                continueLiteralUtf8(text, textIndex, consumedUtf8, secretByte, next)
                continue
            }
            if (percentByteEquals(text, textIndex, secretByte)) {
                next.add(packMatchState(textIndex + 3, 0))
            }
            if (plusAsSpace && secretByte == ' '.code && text[textIndex] == '+') {
                next.add(packMatchState(textIndex + 1, 0))
            }
            val codePoint = literalCodePointAt(text, textIndex)
            if (codePoint < 0) continue
            if (utf8ByteAt(codePoint, 0) != secretByte) continue
            val utf8Length = utf8ByteLength(codePoint)
            if (utf8Length == 1) {
                next.add(packMatchState(textIndex + Character.charCount(codePoint), 0))
            } else {
                next.add(packMatchState(textIndex, 1))
            }
        }
        val spare = current
        current = next
        next = spare
    }
    if (current.isEmpty()) return -1
    var best = -1
    for (state in current) {
        if (unpackMatchConsumed(state) != 0) continue
        val textIndex = unpackMatchIndex(state)
        if (textIndex > best) best = textIndex
    }
    return best
}

/**
 * O(1) first-byte filter: a match can start only as a literal UTF-8 first byte,
 * a `%XX` encoding of that byte, or `+` when form decoding maps plus to space.
 */
private fun matchesSecretFirstByte(text: String, start: Int, secretBytes: ByteArray, plusAsSpace: Boolean): Boolean {
    val secretByte = secretBytes[0].toInt() and 0xFF
    if (percentByteEquals(text, start, secretByte)) return true
    if (plusAsSpace && secretBytes[0] == ' '.code.toByte() && text[start] == '+') return true
    val codePoint = literalCodePointAt(text, start)
    return codePoint >= 0 && utf8ByteAt(codePoint, 0) == secretByte
}

private fun continueLiteralUtf8(
    text: String,
    textIndex: Int,
    consumedUtf8: Int,
    secretByte: Int,
    next: HashSet<Long>,
) {
    val codePoint = literalCodePointAt(text, textIndex)
    if (codePoint < 0) return
    val utf8Length = utf8ByteLength(codePoint)
    if (consumedUtf8 >= utf8Length) return
    if (utf8ByteAt(codePoint, consumedUtf8) != secretByte) return
    val nextConsumed = consumedUtf8 + 1
    if (nextConsumed == utf8Length) {
        next.add(packMatchState(textIndex + Character.charCount(codePoint), 0))
    } else {
        next.add(packMatchState(textIndex, nextConsumed))
    }
}

private fun literalCodePointAt(text: String, index: Int): Int {
    if (index >= text.length) return -1
    val ch = text[index]
    if (Character.isLowSurrogate(ch)) return -1
    val codePoint = Character.codePointAt(text, index)
    if (Character.charCount(codePoint) == 1 && Character.isSurrogate(ch)) return -1
    return codePoint
}

private fun utf8ByteLength(codePoint: Int): Int = when {
    codePoint <= 0x7F -> 1
    codePoint <= 0x7FF -> 2
    codePoint <= 0xFFFF -> 3
    else -> 4
}

private fun utf8ByteAt(codePoint: Int, index: Int): Int = when (utf8ByteLength(codePoint)) {
    1 -> codePoint
    2 -> if (index == 0) 0xC0 or (codePoint shr 6) else 0x80 or (codePoint and 0x3F)
    3 -> when (index) {
        0 -> 0xE0 or (codePoint shr 12)
        1 -> 0x80 or ((codePoint shr 6) and 0x3F)
        else -> 0x80 or (codePoint and 0x3F)
    }
    else -> when (index) {
        0 -> 0xF0 or (codePoint shr 18)
        1 -> 0x80 or ((codePoint shr 12) and 0x3F)
        2 -> 0x80 or ((codePoint shr 6) and 0x3F)
        else -> 0x80 or (codePoint and 0x3F)
    }
}

private fun packMatchState(textIndex: Int, consumedUtf8: Int): Long =
    (textIndex.toLong() shl 3) or consumedUtf8.toLong()

private fun unpackMatchIndex(state: Long): Int = (state ushr 3).toInt()

private fun unpackMatchConsumed(state: Long): Int = (state and 7L).toInt()

private fun percentByteEquals(text: String, index: Int, secretByte: Int): Boolean {
    if (index + 2 >= text.length || text[index] != '%') return false
    val high = hexValue(text[index + 1])
    val low = hexValue(text[index + 2])
    if (high < 0 || low < 0) return false
    return ((high shl 4) or low) == secretByte
}

private fun hexValue(ch: Char): Int = when (ch) {
    in '0'..'9' -> ch - '0'
    in 'a'..'f' -> ch - 'a' + 10
    in 'A'..'F' -> ch - 'A' + 10
    else -> -1
}

private fun rejectCleartextSecretTransport(url: String, allowPrivate: Boolean) {
    val scheme = url.substringBefore("://", missingDelimiterValue = "").lowercase()
    if (scheme == "https") return
    if (allowPrivate) return
    throw PlatformException(403, "Injected secrets require HTTPS")
}
