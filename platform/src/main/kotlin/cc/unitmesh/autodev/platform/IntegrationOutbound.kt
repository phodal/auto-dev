package cc.unitmesh.autodev.platform

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.net.URI

internal val integrationKinds = setOf(
    "slack", "slack_thread", "discord", "discord_thread", "github", "github_pr", "custom",
)

private val plaintextCredentialKeys = setOf(
    "bot_token", "token", "access_token", "webhook_secret", "api_token",
)

private val slackHosts = setOf("slack.com", "www.slack.com")
private val discordHosts = setOf("discord.com", "www.discord.com", "discordapp.com")
private val githubHosts = setOf("api.github.com")

internal data class IntegrationDelivery(
    val url: String,
    val headers: Map<String, String>,
    val body: String,
    val host: String,
)

internal suspend fun deliverIntegration(
    service: PlatformService,
    http: HttpFetch,
    integration: Record,
    text: String,
    compiled: CompiledAgentConfig? = null,
): String {
    val current = service.store.get("integration", integration.id)
        ?: throw PlatformException(404, "Integration not found")
    if (!integrationEnabled(current)) throw PlatformException(409, "Integration is disabled")
    if (text.isBlank()) throw PlatformException(400, "text is required")
    val kind = current.data.str("kind") ?: "custom"
    val settings = current.data.obj("settings") ?: JsonObject(emptyMap())
    val secretId = settings.str("secret_id")
        ?: throw PlatformException(400, "Integration secret_id is required")
    val credential = resolveIntegrationSecret(service, current, secretId, destinationHost(kind, settings, service.allowPrivateNetwork))
    val request = buildIntegrationDelivery(kind, settings, text, credential, service.allowPrivateNetwork)
    requireSecretHost(service, current, secretId, request.host)
    rejectAgentDisallowedHost(compiled, request.url)
    val exchange = try {
        http.exchange(
            "POST",
            request.url,
            request.headers,
            request.body,
            service.allowPrivateNetwork,
            credentialsInUrl = false,
        )
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: IllegalArgumentException) {
        throw PlatformException(403, failure.message ?: "Integration destination is blocked")
    } catch (_: Exception) {
        throw PlatformException(502, "Integration delivery failed")
    }
    if (!integrationSucceeded(kind, exchange.status, exchange.body)) {
        throw PlatformException(502, "Integration delivery failed with HTTP ${exchange.status}")
    }
    val result = jsonOf(
        "delivered" to true,
        "integration_id" to current.id,
        "kind" to kind,
        "status" to exchange.status,
    )
    current.projectId?.let { projectId ->
        service.store.appendEvent(
            projectId,
            current.id,
            jsonOf(
                "event_kind" to "integration_post",
                "integration_id" to current.id,
                "kind" to kind,
                "delivered" to true,
                "status" to exchange.status,
            ),
        )
    }
    return result.toString()
}

private fun destinationHost(kind: String, settings: JsonObject, allowPrivate: Boolean): String =
    buildIntegrationDelivery(kind, settings, "preview", "preview-token", allowPrivate).host

private fun resolveIntegrationSecret(
    service: PlatformService,
    integration: Record,
    secretId: String,
    host: String,
): String {
    val orgId = integration.orgId ?: throw PlatformException(404, "Secret not found")
    val projectId = integration.projectId ?: throw PlatformException(404, "Integration not found")
    val secret = service.store.get("secret", secretId) ?: throw PlatformException(404, "Secret not found")
    if (secret.orgId != orgId) throw PlatformException(404, "Secret not found")
    if (!service.granted(projectId, "secret", secretId)) {
        throw PlatformException(403, "Secret is not granted to this project")
    }
    requireSecretHost(service, integration, secretId, host)
    return service.secretValue(orgId, secretId)
}

private fun rejectAgentDisallowedHost(compiled: CompiledAgentConfig?, url: String) {
    val allowed = compiled?.allowedHosts.orEmpty()
    if (allowed.isEmpty()) return
    val host = URI(url).host?.lowercase() ?: throw PlatformException(400, "Integration destination host is required")
    if (allowed.none { it.equals(host, ignoreCase = true) }) {
        throw PlatformException(403, "Host is not on the allowlist")
    }
}

private fun requireSecretHost(service: PlatformService, integration: Record, secretId: String, host: String) {
    val secret = service.store.get("secret", secretId) ?: throw PlatformException(404, "Secret not found")
    if (secret.orgId != integration.orgId) throw PlatformException(404, "Secret not found")
    val allowed = allowedHosts(secret.data)
    if (allowed.isEmpty() || allowed.none { it.equals(host, ignoreCase = true) }) {
        throw PlatformException(403, "Host is not on the secret allowlist")
    }
}

/** Build a provider-specific outbound request. Destination URLs come from settings, never from the agent. */
internal fun buildIntegrationDelivery(
    kind: String,
    settings: JsonObject,
    text: String,
    credential: String,
    allowPrivate: Boolean,
): IntegrationDelivery {
    val family = integrationFamily(kind)
    return when (family) {
        "slack" -> slackDelivery(settings, text, credential, allowPrivate)
        "discord" -> discordDelivery(settings, text, credential, allowPrivate)
        "github" -> githubDelivery(settings, text, credential, allowPrivate)
        else -> customDelivery(settings, text, credential, allowPrivate)
    }
}

internal fun integrationFamily(kind: String): String = when (kind) {
    "slack", "slack_thread" -> "slack"
    "discord", "discord_thread" -> "discord"
    "github", "github_pr" -> "github"
    else -> "custom"
}

internal fun integrationEnabled(record: Record): Boolean {
    if (record.data.bool("enabled") == false) return false
    if (record.data.str("state") in setOf("disabled", "disconnected")) return false
    if (record.data.obj("settings")?.bool("enabled") == false) return false
    return true
}

internal fun rejectPlaintextIntegrationCredentials(settings: JsonObject) {
    plaintextCredentialKeys.forEach { key ->
        if (!settings.str(key).isNullOrBlank()) {
            throw PlatformException(400, "Integration credentials must be stored as secret_id references")
        }
    }
}

internal fun publicIntegrationSettings(settings: JsonObject): JsonObject =
    JsonObject(settings.filterKeys { it !in plaintextCredentialKeys && it != "signing_secret" })

internal fun integrationSucceeded(kind: String, status: Int, body: String): Boolean {
    if (status !in 200..299) return false
    if (integrationFamily(kind) != "slack") return true
    val parsed = runCatching { platformJson.parseToJsonElement(body).jsonObject }.getOrNull() ?: return false
    return parsed.bool("ok") == true
}

private fun slackDelivery(settings: JsonObject, text: String, credential: String, allowPrivate: Boolean): IntegrationDelivery {
    val channel = requireDestinationId(
        settings.str("channel") ?: settings.str("channel_id"),
        "Slack channel",
    )
    val base = officialApiBase("slack", settings, "https://slack.com", slackHosts, allowPrivate)
    val payload = jsonOf(
        "channel" to channel,
        "text" to text,
        "thread_ts" to settings.str("thread_ts"),
    )
    return delivery("$base/api/chat.postMessage", mapOf("Authorization" to bearer(credential)), payload.toString())
}

private fun discordDelivery(settings: JsonObject, text: String, credential: String, allowPrivate: Boolean): IntegrationDelivery {
    val channel = requireDestinationId(
        settings.str("channel_id") ?: settings.str("channel"),
        "Discord channel_id",
    )
    val base = officialApiBase("discord", settings, "https://discord.com", discordHosts, allowPrivate)
    val token = if (credential.startsWith("Bot ", ignoreCase = true)) credential else "Bot $credential"
    return delivery(
        "$base/api/v10/channels/$channel/messages",
        mapOf("Authorization" to token),
        jsonOf("content" to text).toString(),
    )
}

private fun githubDelivery(settings: JsonObject, text: String, credential: String, allowPrivate: Boolean): IntegrationDelivery {
    val owner = requireDestinationId(settings.str("owner"), "GitHub owner")
    val repo = requireDestinationId(settings.str("repo"), "GitHub repo")
    val issue = requireDestinationId(
        settings.str("issue_number") ?: settings.str("pull_number") ?: settings.int("issue_number")?.toString()
            ?: settings.int("pull_number")?.toString(),
        "GitHub issue_number or pull_number",
    )
    val base = officialApiBase("github", settings, "https://api.github.com", githubHosts, allowPrivate)
    return delivery(
        "$base/repos/$owner/$repo/issues/$issue/comments",
        mapOf(
            "Authorization" to bearer(credential),
            "Accept" to "application/vnd.github+json",
            "X-GitHub-Api-Version" to "2022-11-28",
        ),
        jsonOf("body" to text).toString(),
    )
}

private fun customDelivery(settings: JsonObject, text: String, credential: String, allowPrivate: Boolean): IntegrationDelivery {
    val url = settings.str("webhook_url") ?: throw PlatformException(400, "Custom webhook_url is required")
    checkIntegrationUrl(url, allowPrivate)
    val body = jsonOf("text" to text, "message" to text).toString()
    return delivery(
        url,
        mapOf("Webhook-Signature" to "sha256=" + hmacSha256Hex(credential, body)),
        body,
    )
}

private fun officialApiBase(
    family: String,
    settings: JsonObject,
    defaultBase: String,
    officialHosts: Set<String>,
    allowPrivate: Boolean,
): String {
    val override = settings.str("api_base")?.trim()?.trimEnd('/')
    if (override.isNullOrBlank()) return defaultBase
    // Reject unofficial hosts from the URL itself so allowlist failures do not depend on DNS.
    inspectIntegrationUrl(override)
    val host = hostOfUrl(override)
    if (host !in officialHosts && !allowPrivate) {
        throw PlatformException(403, "Integration api_base host is not allowed for $family")
    }
    checkIntegrationUrl(override, allowPrivate)
    return override
}

private fun inspectIntegrationUrl(url: String) {
    val uri = try {
        URI(url)
    } catch (_: Exception) {
        throw PlatformException(400, "Integration destination URL is invalid")
    }
    if (uri.scheme != "http" && uri.scheme != "https") {
        throw PlatformException(403, "Only HTTP(S) URLs are allowed")
    }
    if (uri.host.isNullOrBlank()) throw PlatformException(400, "Integration destination host is required")
    if (uri.userInfo != null) throw PlatformException(403, "URL must not contain credentials")
}

private fun checkIntegrationUrl(url: String, allowPrivate: Boolean) {
    try {
        UrlPolicy.checkPublicHttp(url, allowPrivate)
    } catch (failure: IllegalArgumentException) {
        throw PlatformException(403, failure.message ?: "Integration destination is blocked")
    } catch (failure: java.net.UnknownHostException) {
        throw PlatformException(502, "Integration destination could not be resolved")
    }
}

private fun delivery(url: String, headers: Map<String, String>, body: String) = IntegrationDelivery(
    url = url,
    headers = headers + ("Content-Type" to "application/json"),
    body = body,
    host = hostOfUrl(url),
)

private fun bearer(credential: String) =
    if (credential.startsWith("Bearer ", ignoreCase = true)) credential else "Bearer $credential"

private fun hostOfUrl(url: String): String =
    URI(url).host?.lowercase() ?: throw PlatformException(400, "Integration destination host is required")

private fun requireDestinationId(value: String?, label: String): String {
    val id = value?.trim().orEmpty()
    if (id.isEmpty()) throw PlatformException(400, "$label is required")
    if (!id.matches(Regex("[A-Za-z0-9._:-]+"))) throw PlatformException(400, "$label is invalid")
    return id
}
