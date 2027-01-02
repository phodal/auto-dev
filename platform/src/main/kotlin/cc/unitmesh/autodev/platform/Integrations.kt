package cc.unitmesh.autodev.platform

import kotlinx.serialization.json.JsonArray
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
        "discord_thread", "discord" -> {
            val interaction = isDiscordInteraction(body)
            IntegrationEvent(
                text = discordInboundText(body, interaction),
                actor = jsonOf(
                    "provider" to "discord",
                    "provider_user_id" to (
                        body.obj("author")?.str("id")
                            ?: body.obj("member")?.obj("user")?.str("id")
                            ?: body.obj("user")?.str("id")
                            ?: body.obj("d")?.obj("author")?.str("id")
                            ?: "unknown"
                        ),
                    "display_name" to (
                        body.obj("author")?.str("username")
                            ?: body.obj("member")?.obj("user")?.str("username")
                            ?: body.obj("user")?.str("username")
                            ?: "discord-user"
                        ),
                ),
                kind = "discord_thread",
                thread = jsonOf(
                    "channel_id" to (body.str("channel_id") ?: body.obj("d")?.str("channel_id")),
                    "message_id" to if (interaction) {
                        body.obj("message")?.str("id")
                    } else {
                        body.str("id") ?: body.obj("d")?.str("id")
                    },
                    "interaction" to interaction,
                ),
            )
        }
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
                "comment_id" to (
                    body.obj("comment")?.int("in_reply_to_id")?.toString()
                        ?: body.obj("comment")?.str("in_reply_to_id")
                        ?: body.obj("comment")?.int("id")?.toString()
                        ?: body.obj("comment")?.str("id")
                    ),
                "review_comment" to (
                    body.obj("comment")?.str("pull_request_review_id") != null ||
                        body.obj("comment")?.int("pull_request_review_id") != null ||
                        body.obj("comment")?.str("in_reply_to_id") != null ||
                        body.obj("comment")?.int("in_reply_to_id") != null
                    ),
            ),
        )
        else -> IntegrationEvent(body.str("text") ?: body.str("message") ?: body.toString(), body.obj("actor"), "custom")
    }

    fun discordInboundText(body: JsonObject, interaction: Boolean = isDiscordInteraction(body)): String {
        if (interaction) {
            val parts = mutableListOf<String>()
            val data = body.obj("data")
            data?.str("name")?.takeIf { it.isNotBlank() }?.let { parts += "/$it" }
            data?.str("custom_id")?.takeIf { it.isNotBlank() }?.let { parts += it }
            data?.arr("options")?.let { options ->
                formatDiscordOptions(options).takeIf { it.isNotBlank() }?.let { parts += it }
            }
            // MESSAGE commands put the selected message under data.resolved.messages[target_id].
            data?.str("target_id")?.let { targetId ->
                data.obj("resolved")?.obj("messages")?.obj(targetId)?.str("content")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { parts += it }
            }
            body.str("content")?.takeIf { it.isNotBlank() }?.let { parts += it }
            body.obj("message")?.str("content")?.takeIf { it.isNotBlank() }?.let { parts += it }
            // Never fall back to the raw interaction body: it contains the interaction token.
            return parts.joinToString(" ").ifBlank { "discord interaction" }
        }
        body.str("content")?.takeIf { it.isNotBlank() }?.let { return it }
        body.obj("d")?.str("content")?.takeIf { it.isNotBlank() }?.let { return it }
        return body.str("text") ?: body.toString()
    }

    fun isSelfAuthored(kind: String, body: JsonObject, settings: JsonObject): Boolean {
        val configured = listOf("bot_user_id", "bot_id", "bot_login", "account_login")
            .mapNotNull { settings.str(it)?.takeIf { value -> value.isNotBlank() } }
            .toSet()
        return when (kind) {
            "slack_thread", "slack" -> {
                val event = body.obj("event") ?: body
                if (!event.str("bot_id").isNullOrBlank() || !body.str("bot_id").isNullOrBlank()) return true
                if (event.str("subtype") == "bot_message" || body.str("subtype") == "bot_message") return true
                listOfNotNull(event.str("user"), event.str("bot_id"), body.str("user"), body.str("bot_id"))
                    .any { it in configured }
            }
            "discord_thread", "discord" -> {
                val authors = listOfNotNull(
                    body.obj("author"),
                    body.obj("member")?.obj("user"),
                    body.obj("user"),
                    body.obj("d")?.obj("author"),
                )
                if (authors.any { it.bool("bot") == true }) return true
                authors.mapNotNull { it.str("id") }.any { it in configured }
            }
            "github_pr", "github" -> {
                val sender = body.obj("sender")
                if (sender?.str("type").equals("Bot", ignoreCase = true)) return true
                val login = sender?.str("login")
                login != null && login in configured
            }
            else -> false
        }
    }

    fun isDiscordInteraction(body: JsonObject): Boolean {
        if (body.str("token").isNullOrBlank() && body.obj("data") == null) return false
        val type = body.int("type") ?: body.str("type")?.toIntOrNull()
        return type != null && type in 1..5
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

private fun formatDiscordOptions(options: JsonArray): String =
    options.mapNotNull { element ->
        val option = element as? JsonObject ?: return@mapNotNull null
        val name = option.str("name") ?: return@mapNotNull null
        val nested = option.arr("options")
        val value = option.str("value")
        when {
            nested.isNotEmpty() -> listOf(name, formatDiscordOptions(nested)).filter { it.isNotBlank() }.joinToString(" ")
            !value.isNullOrBlank() -> "$name=$value"
            else -> name
        }
    }.joinToString(" ")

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
