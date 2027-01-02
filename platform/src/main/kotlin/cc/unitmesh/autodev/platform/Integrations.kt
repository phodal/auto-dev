package cc.unitmesh.autodev.platform

import kotlinx.serialization.json.JsonObject

data class IntegrationEvent(
    val text: String,
    val actor: JsonObject?,
    val kind: String,
    val thread: JsonObject? = null,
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
            thread = jsonOf(
                "channel" to (body.obj("event")?.str("channel") ?: body.str("channel") ?: body.str("channel_id")),
                "thread_ts" to (body.obj("event")?.str("thread_ts") ?: body.obj("event")?.str("ts") ?: body.str("thread_ts") ?: body.str("ts")),
            ),
        )
        "discord_thread", "discord" -> IntegrationEvent(
            text = body.str("content") ?: body.obj("d")?.str("content") ?: body.str("text") ?: body.toString(),
            actor = jsonOf(
                "provider" to "discord",
                "provider_user_id" to (body.obj("author")?.str("id") ?: body.obj("d")?.obj("author")?.str("id") ?: "unknown"),
                "display_name" to (body.obj("author")?.str("username") ?: "discord-user"),
            ),
            kind = "discord_thread",
            thread = jsonOf(
                "channel_id" to (body.str("channel_id") ?: body.obj("d")?.str("channel_id")),
                "message_id" to (body.str("id") ?: body.obj("d")?.str("id")),
            ),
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
            thread = jsonOf(
                "owner" to (body.obj("repository")?.obj("owner")?.str("login") ?: body.obj("repository")?.str("full_name")?.substringBefore('/')),
                "repo" to (body.obj("repository")?.str("name") ?: body.obj("repository")?.str("full_name")?.substringAfter('/', "")),
                "issue_number" to (
                    body.obj("issue")?.int("number")?.toString()
                        ?: body.obj("pull_request")?.int("number")?.toString()
                        ?: body.obj("issue")?.str("number")
                        ?: body.obj("pull_request")?.str("number")
                    ),
                "comment_id" to (body.obj("comment")?.int("id")?.toString() ?: body.obj("comment")?.str("id")),
                "review_comment" to (body.obj("comment")?.str("pull_request_review_id") != null || body.obj("comment")?.int("pull_request_review_id") != null),
            ),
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

    fun verifyDiscord(publicKeyHex: String, signatureHex: String?, timestamp: String?, body: String): Boolean {
        if (signatureHex.isNullOrBlank() || timestamp.isNullOrBlank() || publicKeyHex.isBlank()) return false
        return try {
            val keyBytes = decodeHex(publicKeyHex)
            val signature = decodeHex(signatureHex)
            val key = java.security.KeyFactory.getInstance("Ed25519")
                .generatePublic(java.security.spec.X509EncodedKeySpec(ed25519X509(keyBytes)))
            val verifier = java.security.Signature.getInstance("Ed25519")
            verifier.initVerify(key)
            verifier.update((timestamp + body).toByteArray())
            verifier.verify(signature)
        } catch (_: Exception) {
            false
        }
    }
}

private fun decodeHex(value: String): ByteArray {
    val clean = value.trim()
    require(clean.length % 2 == 0)
    return ByteArray(clean.length / 2) { index ->
        clean.substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }
}

private fun ed25519X509(raw: ByteArray): ByteArray {
    require(raw.size == 32)
    // SubjectPublicKeyInfo prefix for a raw 32-byte Ed25519 key.
    return byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
    ) + raw
}
