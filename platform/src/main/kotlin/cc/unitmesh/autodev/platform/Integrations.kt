package cc.unitmesh.autodev.platform

import kotlinx.serialization.json.JsonObject

data class IntegrationEvent(
    val text: String,
    val actor: JsonObject?,
    val kind: String,
)

/** Normalize Slack, Discord, GitHub, and custom payloads into an agent input. */
object Integrations {
    fun parse(kind: String, body: JsonObject): IntegrationEvent = when (kind) {
        "slack_thread", "slack" -> IntegrationEvent(
            text = body.obj("event")?.str("text") ?: body.str("text") ?: body.toString(),
            actor = jsonOf(
                "provider" to "slack",
                "provider_user_id" to (body.obj("event")?.str("user") ?: body.str("user") ?: "unknown"),
                "display_name" to (body.obj("event")?.str("user") ?: "slack-user"),
            ),
            kind = "slack_thread",
        )
        "discord_thread", "discord" -> IntegrationEvent(
            text = body.str("content") ?: body.obj("d")?.str("content") ?: body.str("text") ?: body.toString(),
            actor = jsonOf(
                "provider" to "discord",
                "provider_user_id" to (body.obj("author")?.str("id") ?: body.obj("d")?.obj("author")?.str("id") ?: "unknown"),
                "display_name" to (body.obj("author")?.str("username") ?: "discord-user"),
            ),
            kind = "discord_thread",
        )
        "github_pr", "github" -> IntegrationEvent(
            text = body.str("text")
                ?: body.obj("pull_request")?.str("title")
                ?: body.obj("comment")?.str("body")
                ?: body.toString(),
            actor = jsonOf(
                "provider" to "github",
                "provider_user_id" to (body.obj("sender")?.str("login") ?: "unknown"),
                "display_name" to (body.obj("sender")?.str("login") ?: "github-user"),
            ),
            kind = "github_pr",
        )
        else -> IntegrationEvent(body.str("text") ?: body.str("message") ?: body.toString(), body.obj("actor"), "custom")
    }

    fun verifySlack(secret: String, timestamp: String?, signature: String?, body: String, nowSeconds: Long = System.currentTimeMillis() / 1000): Boolean {
        if (timestamp.isNullOrBlank() || signature.isNullOrBlank()) return false
        val stamped = timestamp.toLongOrNull() ?: return false
        if (kotlin.math.abs(nowSeconds - stamped) > 60 * 5) return false
        val expected = "v0=" + hmacSha256Hex(secret, "v0:$timestamp:$body")
        return signature == expected
    }
}
