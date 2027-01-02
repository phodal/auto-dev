package cc.unitmesh.autodev.platform

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

internal const val SECRET_PLACEHOLDER_PREFIX = "{{secret:"
internal const val SECRET_PLACEHOLDER_SUFFIX = "}}"

private val placeholderPattern = Regex("""\{\{secret:([A-Za-z0-9._:-]+)\}\}""")
private val redirectStatuses = setOf(301, 302, 303, 307, 308)
private val credentialHeaderNames = setOf(
    "authorization", "proxy-authorization", "x-api-key", "api-key", "webhook-signature", "cookie",
)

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
        val injected = linkedSetOf<String>()
        repeat(6) { hop ->
            rejectDisallowedHost(agent, compiled, currentUrl)
            UrlPolicy.checkPublicHttp(currentUrl, allowPrivate)
            val host = hostOf(currentUrl)
            val injection = inject(agent, currentUrl, currentHeaders, currentBody)
            if (injection.secrets.isNotEmpty()) {
                if (boundHost == null) boundHost = host
                if (host != boundHost) {
                    throw PlatformException(403, "Redirect must not carry an injected credential to a different host")
                }
                injected += injection.secrets
                remember(agent.id, injection.secrets)
            }
            val sendHeaders = if (boundHost != null && host != boundHost) stripCredentials(injection.headers) else injection.headers
            val sendUrl = if (boundHost != null && host != boundHost) injection.url.withoutInjectedSecrets(injection.secrets) else injection.url
            val sendBody = if (boundHost != null && host != boundHost) injection.body?.withoutInjectedSecrets(injection.secrets) else injection.body
            val response = http.exchange(currentMethod, sendUrl, sendHeaders, sendBody, allowPrivate)
            val redacted = response.copy(body = redact(agent, response.body, injected))
            if (response.status !in redirectStatuses) return redacted
            val location = response.header("location") ?: return redacted
            val next = resolveRedirect(currentUrl, location)
            val nextHost = hostOf(next)
            currentUrl = next
            currentHeaders = if (nextHost != host) stripCredentials(headers) else headers
            if (response.status == 303 || ((response.status == 301 || response.status == 302) && currentMethod != "GET" && currentMethod != "HEAD")) {
                currentMethod = "GET"
                currentBody = null
            }
            if (hop == 5) throw PlatformException(502, "Too many redirects")
        }
        throw PlatformException(502, "Too many redirects")
    }

    fun redact(agent: Record, text: String, extra: Collection<String> = emptyList()): String {
        var redacted = text
        val values = (liveSecrets[agent.id].orEmpty() + extra + orgSecretValues(agent.orgId)).filter { it.length >= 4 }.distinct()
            .sortedByDescending { it.length }
        values.forEach { secret ->
            if (secret.isNotEmpty() && redacted.contains(secret)) {
                redacted = redacted.replace(secret, "[redacted]")
            }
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
        val ids = linkedSetOf<String>()
        fun collect(text: String?) {
            if (text.isNullOrBlank()) return
            placeholderPattern.findAll(text).forEach { ids += it.groupValues[1] }
        }
        collect(url)
        headers.values.forEach(::collect)
        collect(body)
        if (ids.isEmpty()) return InjectedRequest(url, headers, body, emptyList())
        val host = hostOf(url)
        val replacements = ids.associateWith { secretId -> resolveSecret(agent, secretId, host) }
        fun replace(text: String): String {
            var next = text
            replacements.forEach { (id, value) -> next = next.replace(placeholder(id), value) }
            return next
        }
        return InjectedRequest(
            url = replace(url),
            headers = headers.mapValues { replace(it.value) },
            body = body?.let(::replace),
            secrets = replacements.values.flatMap { secret ->
                val token = oauthToken(secret)
                listOfNotNull(secret, token).distinct()
            },
        )
    }

    private fun resolveSecret(agent: Record, secretId: String, host: String): String {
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
        return oauthToken(raw) ?: raw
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
    )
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

private fun hostOf(url: String): String =
    URI(url).host?.lowercase() ?: throw PlatformException(400, "URL host is required")

private fun resolveRedirect(current: String, location: String): String {
    val resolved = URI(current).resolve(location)
    return resolved.toString()
}

private fun stripCredentials(headers: Map<String, String>): Map<String, String> =
    headers.filterKeys { it.lowercase() !in credentialHeaderNames }

private fun oauthToken(raw: String): String? =
    runCatching { platformJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()?.str("access_token")

private fun String.withoutInjectedSecrets(secrets: Collection<String>): String {
    var next = this
    secrets.filter { it.isNotEmpty() }.forEach { next = next.replace(it, "[redacted]") }
    return next
}
