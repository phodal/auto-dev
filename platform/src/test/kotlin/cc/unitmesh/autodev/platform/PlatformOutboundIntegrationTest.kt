package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlatformOutboundIntegrationTest {
    @Test fun slackDiscordGithubAndCustomDeliverThroughLocalFakes() {
        FakeProvider().use { fake ->
            withRuntime("outbound-deliver", allowPrivate = true) { fixture ->
                val slack = fixture.configured("slackbot", "slack_thread", jsonOf(
                    "signing_secret" to "slack-secret",
                    "secret_id" to fixture.tokenSecret("slack-bot-token", fake.host),
                    "channel" to "C123",
                    "api_base" to fake.base,
                ))
                val discord = fixture.configured("discordbot", "discord_thread", jsonOf(
                    "signing_secret" to "discord-public",
                    "secret_id" to fixture.tokenSecret("discord-bot-token", fake.host),
                    "channel_id" to "999",
                    "api_base" to fake.base,
                ))
                val github = fixture.configured("reviews", "github_pr", jsonOf(
                    "signing_secret" to "github-secret",
                    "secret_id" to fixture.tokenSecret("github-token", fake.host),
                    "owner" to "acme",
                    "repo" to "app",
                    "issue_number" to "7",
                    "api_base" to fake.base,
                ))
                val custom = fixture.configured("hook", "custom", jsonOf(
                    "signing_secret" to "custom-secret",
                    "secret_id" to fixture.tokenSecret("custom-hook-secret", fake.host),
                    "webhook_url" to "${fake.base}/custom",
                ))

                assertDelivered(fixture, slack, "hello slack")
                assertDelivered(fixture, discord, "hello discord")
                assertDelivered(fixture, github, "hello github")
                assertDelivered(fixture, custom, "hello custom")

                assertTrue(fake.slackBody.get().contains("hello slack"))
                assertTrue(fake.slackAuth.get().contains("slack-bot-token"))
                assertFalse(fake.slackBody.get().contains("thread_ts"))
                assertTrue(fake.discordBody.get().contains("hello discord"))
                assertTrue(fake.discordAuth.get().startsWith("Bot "))
                assertTrue(fake.discordUa.get().startsWith("DiscordBot "))
                assertTrue(fake.discordBody.get().contains("allowed_mentions"))
                assertTrue(fake.githubBody.get().contains("hello github"))
                assertTrue(fake.githubAuth.get().contains("github-token"))
                assertEquals("AutoDev-Platform/4.0", fake.githubUa.get())
                assertTrue(fake.customBody.get().contains("hello custom"))
                assertEquals("sha256=" + hmacSha256Hex("custom-hook-secret", fake.customBody.get()), fake.customSig.get())

                val events = listOf(slack, discord, github, custom).flatMap { fixture.store.events(it.id) }
                val dumped = events.joinToString { it.second.toString() }
                assertFalse(dumped.contains("slack-bot-token"))
                assertFalse(dumped.contains("discord-bot-token"))
                assertFalse(dumped.contains("github-token"))
                assertFalse(dumped.contains("custom-hook-secret"))
            }
        }
    }

    @Test fun missingCredentialsDisabledAndRemoteErrorsFailClosed() {
        FakeProvider(status = 500).use { fake ->
            withRuntime("outbound-fail", allowPrivate = true) { fixture ->
                val inboundOnly = fixture.service.createIntegration(
                    fixture.owner, fixture.project, "slackbot", "slack_thread",
                    jsonOf("signing_secret" to "slack-secret"),
                )
                val inboundRecord = fixture.store.get("integration", inboundOnly.str("id")!!)!!
                val missing = assertFailsWith<PlatformException> {
                    runBlocking { fixture.runtime.postIntegration(inboundRecord, "hello") }
                }
                assertEquals(400, missing.status)
                assertTrue(fixture.store.events(inboundRecord.id).none { it.second.str("event_kind") == "integration_post" })

                val secretId = fixture.tokenSecret("slack-bot-token", fake.host)
                val created = fixture.configured("live", "slack_thread", jsonOf(
                    "secret_id" to secretId,
                    "channel" to "C123",
                    "api_base" to fake.base,
                ))
                fixture.store.update("integration", created.id) { current ->
                    JsonObject(current.data + ("state" to kotlinx.serialization.json.JsonPrimitive("disabled")))
                }
                val disabled = fixture.store.get("integration", created.id)!!
                val disabledFailure = assertFailsWith<PlatformException> {
                    runBlocking { fixture.runtime.postIntegration(disabled, "hello") }
                }
                assertEquals(409, disabledFailure.status)

                fixture.store.update("integration", created.id) { current ->
                    JsonObject(current.data + ("state" to kotlinx.serialization.json.JsonPrimitive("connected")))
                }
                val enabled = fixture.store.get("integration", created.id)!!
                val remote = assertFailsWith<PlatformException> {
                    runBlocking { fixture.runtime.postIntegration(enabled, "hello") }
                }
                assertEquals(502, remote.status)
                assertTrue(fixture.store.events(created.id).none { it.second.str("event_kind") == "integration_post" })
                assertEquals(1, fake.hits.get())
            }
        }
    }

    @Test fun outboundHonorsSecretAllowlistAndRejectsOpenProxyApiBase() {
        FakeProvider().use { fake ->
            withRuntime("outbound-allowlist", allowPrivate = true) { fixture ->
                val secret = fixture.service.createSecret(
                    fixture.owner, "slack", "slack-bot-token", allowedHosts = listOf("slack.com"),
                )
                fixture.service.grant(fixture.owner, "secret", secret.str("id")!!, fixture.project)
                val integration = fixture.configured("slackbot", "slack_thread", jsonOf(
                    "secret_id" to secret.str("id"),
                    "channel" to "C123",
                    "api_base" to fake.base,
                ))
                val denied = assertFailsWith<PlatformException> {
                    runBlocking { fixture.runtime.postIntegration(integration, "hello") }
                }
                assertEquals(403, denied.status)
                assertEquals(0, fake.hits.get())
            }
            withRuntime("outbound-ssrf", allowPrivate = false) { fixture ->
                val secret = fixture.service.createSecret(
                    fixture.owner, "hook", "custom-hook-secret", allowedHosts = listOf("127.0.0.1"),
                )
                fixture.service.grant(fixture.owner, "secret", secret.str("id")!!, fixture.project)
                val blocked = assertFailsWith<PlatformException> {
                    fixture.service.createIntegration(
                        fixture.owner, fixture.project, "hook", "custom",
                        jsonOf("secret_id" to secret.str("id"), "webhook_url" to "${fake.base}/custom"),
                    )
                }
                assertEquals(403, blocked.status)
            }
            withRuntime("outbound-proxy", allowPrivate = false) { fixture ->
                val secret = fixture.service.createSecret(
                    fixture.owner, "slack", "slack-bot-token", allowedHosts = listOf("evil.example"),
                )
                fixture.service.grant(fixture.owner, "secret", secret.str("id")!!, fixture.project)
                val integration = fixture.configured("slackbot", "slack_thread", jsonOf(
                    "secret_id" to secret.str("id"),
                    "channel" to "C123",
                    "api_base" to "https://evil.example",
                ))
                val denied = assertFailsWith<PlatformException> {
                    runBlocking { fixture.runtime.postIntegration(integration, "hello") }
                }
                assertEquals(403, denied.status)
                assertTrue(denied.message!!.contains("api_base"), denied.message)
            }
        }
    }

    @Test fun postMessageToolDeliversAndPlaintextTokensAreRejected() {
        FakeProvider().use { fake ->
            withRuntime("outbound-tool", allowPrivate = true) { fixture ->
                val plaintext = assertFailsWith<PlatformException> {
                    fixture.service.createIntegration(
                        fixture.owner, fixture.project, "slackbot", "slack_thread",
                        jsonOf("bot_token" to "xoxb-secret", "channel" to "C123"),
                    )
                }
                assertEquals(400, plaintext.status)

                val integration = fixture.configured("slackbot", "slack_thread", jsonOf(
                    "secret_id" to fixture.tokenSecret("slack-bot-token", fake.host),
                    "channel" to "C123",
                    "api_base" to fake.base,
                ))
                val config = fixture.service.createConfig(
                    fixture.owner, fixture.project,
                    """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"int__slackbot__post_message":{}}}""",
                    "json",
                )
                val launched = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "") }
                val agent = fixture.store.get("agent", launched.str("id")!!)!!
                val compiled = compileAgentConfig(parseConfigSource(config.str("source")!!, "json"))
                val tools = runBlocking { PlatformTools(fixture.service, fixture.runtime, HttpFetch(true)).registrations(agent, compiled) }
                val tool = tools.single { it.tool.name == "int__slackbot__post_message" }.tool
                val result = runBlocking {
                    tool.execute("call-1", jsonOf("text" to "from-tool"), cc.unitmesh.autodev.ai.AbortSignal()) { }
                }
                assertTrue(result.toString().contains("delivered"), result.toString())
                assertTrue(fake.slackBody.get().contains("from-tool"))
                assertTrue(fixture.store.events(integration.id).any { it.second.str("event_kind") == "integration_post" })

                val restricted = fixture.service.createConfig(
                    fixture.owner, fixture.project,
                    """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"int__slackbot__post_message":{}},"egress":{"allowed_hosts":["slack.com"]}}""",
                    "json",
                )
                val restrictedLaunch = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, restricted.str("id"), null, "") }
                val restrictedAgent = fixture.store.get("agent", restrictedLaunch.str("id")!!)!!
                val restrictedCompiled = compileAgentConfig(parseConfigSource(restricted.str("source")!!, "json"))
                val restrictedTools = runBlocking {
                    PlatformTools(fixture.service, fixture.runtime, HttpFetch(true)).registrations(restrictedAgent, restrictedCompiled)
                }
                val restrictedTool = restrictedTools.single { it.tool.name == "int__slackbot__post_message" }.tool
                val blocked = runBlocking {
                    restrictedTool.execute("call-2", jsonOf("text" to "blocked"), cc.unitmesh.autodev.ai.AbortSignal()) { }
                }
                assertTrue(blocked.isError, blocked.toString())
                assertTrue(blocked.toString().contains("allowlist"), blocked.toString())
                assertFalse(fake.slackBody.get().contains("blocked"))
            }
        }
    }

    @Test fun inboundSignatureStillRequiredAndSecretReferenceWorks() {
        withRuntime("outbound-inbound", allowPrivate = true) { fixture ->
            val signing = fixture.service.createSecret(fixture.owner, "slack-sign", "slack-secret", allowedHosts = listOf("slack.com"))
            fixture.service.grant(fixture.owner, "secret", signing.str("id")!!, fixture.project)
            val created = fixture.service.createIntegration(
                fixture.owner, fixture.project, "slackbot", "slack_thread",
                jsonOf("signing_secret_id" to signing.str("id")),
            )
            assertFalse(created.toString().contains("slack-secret"))
            val integration = fixture.store.get("integration", created.str("id")!!)!!
            assertEquals("slack-secret", fixture.service.integrationSigningSecret(integration))
        }
    }

    @Test fun inboundSecretReferenceRequiresProjectGrantAndSameOrg() {
        withRuntime("outbound-inbound-grant", allowPrivate = true) { fixture ->
            val signing = fixture.service.createSecret(fixture.owner, "slack-sign", "slack-secret", allowedHosts = listOf("slack.com"))
            val ungranted = assertFailsWith<PlatformException> {
                fixture.service.createIntegration(
                    fixture.owner, fixture.project, "slackbot", "slack_thread",
                    jsonOf("signing_secret_id" to signing.str("id")),
                )
            }
            assertEquals(403, ungranted.status)

            val other = fixture.service.createProject(fixture.owner, "other")
            fixture.service.grant(fixture.owner, "secret", signing.str("id")!!, fixture.project)
            val crossProject = assertFailsWith<PlatformException> {
                fixture.service.createIntegration(
                    fixture.owner, other.str("id")!!, "slackbot", "slack_thread",
                    jsonOf("signing_secret_id" to signing.str("id")),
                )
            }
            assertEquals(403, crossProject.status)

            val both = assertFailsWith<PlatformException> {
                fixture.service.createIntegration(
                    fixture.owner, fixture.project, "slackbot", "slack_thread",
                    jsonOf("signing_secret" to "plain", "signing_secret_id" to signing.str("id")),
                )
            }
            assertEquals(400, both.status)

            val second = fixture.service.createOrg(fixture.owner, "other-org")
            val otherOwner = fixture.service.authenticate("Bearer ${second.str("token")}")
            val foreign = fixture.service.createSecret(otherOwner, "foreign", "foreign-secret", allowedHosts = listOf("slack.com"))
            val crossOrg = assertFailsWith<PlatformException> {
                fixture.service.createIntegration(
                    fixture.owner, fixture.project, "slackbot", "slack_thread",
                    jsonOf("signing_secret_id" to foreign.str("id")),
                )
            }
            assertEquals(404, crossOrg.status)
        }
    }

    @Test fun inboundThreadContextRepliesToOriginalSlackThread() {
        FakeProvider().use { fake ->
            withRuntime("outbound-thread", allowPrivate = true) { fixture ->
                val integration = fixture.configured("slackbot", "slack_thread", jsonOf(
                    "secret_id" to fixture.tokenSecret("slack-bot-token", fake.host),
                    "channel" to "C123",
                    "api_base" to fake.base,
                ))
                val parsed = Integrations.parse(
                    "slack_thread",
                    platformJson.parseToJsonElement("""{"event":{"text":"from slack","user":"U9","channel":"C123","ts":"111.222","thread_ts":"111.000"}}""").jsonObject,
                )
                val config = fixture.service.createConfig(
                    fixture.owner, fixture.project,
                    """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"int__slackbot__post_message":{}}}""",
                    "json",
                )
                val launched = runBlocking {
                    fixture.runtime.launch(
                        fixture.owner, fixture.project, config.str("id"), null, "",
                        parsed.actor,
                        parsed.thread?.let { JsonObject(it + ("integration_id" to kotlinx.serialization.json.JsonPrimitive(integration.id))) },
                    )
                }
                val agent = fixture.store.get("agent", launched.str("id")!!)!!
                assertEquals("111.000", agent.data.obj("integration_thread")?.str("thread_ts"))
                runBlocking { fixture.runtime.postIntegration(integration, "reply", agent) }
                assertTrue(fake.slackBody.get().contains("111.000"), fake.slackBody.get())
                runBlocking {
                    fixture.runtime.postIntegration(integration, "ignored-target", agent, jsonOf("thread_ts" to "999.000", "channel" to "COTHER"))
                }
                assertTrue(fake.slackBody.get().contains("111.000"), fake.slackBody.get())
                assertFalse(fake.slackBody.get().contains("999.000"), fake.slackBody.get())
                assertFalse(fake.slackBody.get().contains("COTHER"), fake.slackBody.get())
            }
        }
    }

    @Test fun invalidDestinationAndPathSegmentsAreRejected() {
        withRuntime("outbound-ids", allowPrivate = true) { fixture ->
            val invalid = assertFailsWith<PlatformException> {
                fixture.service.createIntegration(
                    fixture.owner, fixture.project, "hook", "custom",
                    jsonOf("webhook_url" to "http://[bad"),
                )
            }
            assertEquals(400, invalid.status)
            assertFalse(invalid.message!!.contains("http://"))
            val traversal = assertFailsWith<PlatformException> {
                fixture.configured("reviews", "github_pr", jsonOf(
                    "secret_id" to fixture.tokenSecret("github-token", "api.github.com"),
                    "owner" to "..",
                    "repo" to "app",
                    "issue_number" to "7",
                ))
                fixture.runtime.let { }
                val integration = fixture.store.list("integration", projectId = fixture.project).last()
                runBlocking { fixture.runtime.postIntegration(integration, "hello") }
            }
            assertEquals(400, traversal.status)
        }
    }

    @Test fun modelTargetAliasesCannotChangeConfiguredDestination() {
        FakeProvider().use { fake ->
            withRuntime("outbound-alias", allowPrivate = true) { fixture ->
                val slack = fixture.configured("slackbot", "slack_thread", jsonOf(
                    "secret_id" to fixture.tokenSecret("slack-bot-token", fake.host),
                    "channel_id" to "C123",
                    "api_base" to fake.base,
                ))
                runBlocking {
                    fixture.runtime.postIntegration(slack, "alias-slack", target = jsonOf("channel" to "COTHER", "thread_ts" to "999.000"))
                }
                assertTrue(fake.slackBody.get().contains("C123"), fake.slackBody.get())
                assertFalse(fake.slackBody.get().contains("COTHER"), fake.slackBody.get())
                assertFalse(fake.slackBody.get().contains("999.000"), fake.slackBody.get())

                val discord = fixture.configured("discordbot", "discord_thread", jsonOf(
                    "secret_id" to fixture.tokenSecret("discord-bot-token", fake.host),
                    "channel" to "999",
                    "api_base" to fake.base,
                ))
                runBlocking {
                    fixture.runtime.postIntegration(discord, "alias-discord", target = jsonOf("channel_id" to "111", "message_id" to "555"))
                }
                assertTrue(fake.discordBody.get().contains("alias-discord"), fake.discordBody.get())
                assertFalse(fake.discordBody.get().contains("555"), fake.discordBody.get())

                val github = fixture.configured("reviews", "github_pr", jsonOf(
                    "secret_id" to fixture.tokenSecret("github-token", fake.host),
                    "owner" to "acme",
                    "repo" to "app",
                    "pull_number" to "7",
                    "api_base" to fake.base,
                ))
                runBlocking {
                    fixture.runtime.postIntegration(github, "alias-github", target = jsonOf("issue_number" to "99"))
                }
                assertEquals("/repos/acme/app/issues/7/comments", fake.githubPath.get())
                assertTrue(fake.githubBody.get().contains("alias-github"), fake.githubBody.get())
            }
        }
    }

    @Test fun githubReviewReplyUsesTopLevelCommentId() {
        val parsed = Integrations.parse(
            "github_pr",
            platformJson.parseToJsonElement(
                """{"comment":{"id":22,"in_reply_to_id":11,"body":"follow up","pull_request_review_id":3},"pull_request":{"number":7},"repository":{"name":"app","owner":{"login":"acme"}},"sender":{"login":"octo"}}""",
            ).jsonObject,
        )
        assertEquals("11", parsed.thread?.str("comment_id"))
        assertEquals(true, parsed.thread?.bool("review_comment"))
    }

    @Test fun discordInteractionDoesNotTreatInteractionIdAsMessageId() {
        val interaction = Integrations.parse(
            "discord_thread",
            platformJson.parseToJsonElement(
                """{"id":"interaction-1","type":2,"token":"tok","channel_id":"999","data":{"name":"ask"},"member":{"user":{"id":"U1","username":"dee"}}}""",
            ).jsonObject,
        )
        assertEquals("999", interaction.thread?.str("channel_id"))
        assertEquals(null, interaction.thread?.str("message_id"))
        assertEquals(true, interaction.thread?.bool("interaction"))

        val withMessage = Integrations.parse(
            "discord_thread",
            platformJson.parseToJsonElement(
                """{"id":"interaction-2","type":3,"token":"tok","channel_id":"999","message":{"id":"msg-9"},"data":{"custom_id":"go"}}""",
            ).jsonObject,
        )
        assertEquals("msg-9", withMessage.thread?.str("message_id"))

        val ordinary = Integrations.parse(
            "discord_thread",
            platformJson.parseToJsonElement("""{"id":"msg-1","channel_id":"999","content":"hi","author":{"id":"U1","username":"dee"}}""").jsonObject,
        )
        assertEquals("msg-1", ordinary.thread?.str("message_id"))
        assertEquals(false, ordinary.thread?.bool("interaction"))
    }

    @Test fun discordSlashCommandInputKeepsOptionsAndOmitsToken() {
        val slash = Integrations.parse(
            "discord_thread",
            platformJson.parseToJsonElement(
                """{"id":"interaction-3","type":2,"token":"super-secret-interaction-token","channel_id":"999","data":{"name":"ask","options":[{"name":"question","type":3,"value":"帮我分析这个错误"}]},"member":{"user":{"id":"U1","username":"dee"}}}""",
            ).jsonObject,
        )
        assertEquals("/ask question=帮我分析这个错误", slash.text)
        assertFalse(slash.text.contains("super-secret-interaction-token"), slash.text)
        assertFalse(slash.text.contains("token"), slash.text)

        val nested = Integrations.parse(
            "discord_thread",
            platformJson.parseToJsonElement(
                """{"id":"interaction-4","type":2,"token":"nested-secret-token","channel_id":"999","data":{"name":"admin","options":[{"name":"user","type":2,"options":[{"name":"promote","type":1,"options":[{"name":"id","type":3,"value":"42"},{"name":"reason","type":3,"value":"oncall"}]}]}]},"message":{"id":"msg-2","content":"please review"}}""",
            ).jsonObject,
        )
        assertEquals("/admin user promote id=42 reason=oncall please review", nested.text)
        assertFalse(nested.text.contains("nested-secret-token"), nested.text)

        val messageCommand = Integrations.parse(
            "discord_thread",
            platformJson.parseToJsonElement(
                """{"id":"interaction-5","type":2,"token":"message-command-secret-token","channel_id":"999","data":{"name":"Analyze","type":3,"target_id":"msg-77","resolved":{"messages":{"msg-77":{"id":"msg-77","content":"stack trace here"}}}},"member":{"user":{"id":"U1","username":"dee"}}}""",
            ).jsonObject,
        )
        assertEquals("/Analyze stack trace here", messageCommand.text)
        assertFalse(messageCommand.text.contains("message-command-secret-token"), messageCommand.text)
        assertFalse(messageCommand.text.contains("token"), messageCommand.text)
    }

    @Test fun inboundReplyClearsStaleFixedTargetFields() {
        FakeProvider().use { fake ->
            withRuntime("outbound-stale-target", allowPrivate = true) { fixture ->
                val discord = fixture.configured("discordbot", "discord_thread", jsonOf(
                    "secret_id" to fixture.tokenSecret("discord-bot-token", fake.host),
                    "channel_id" to "999",
                    "message_id" to "stale-msg",
                    "api_base" to fake.base,
                ))
                val parsed = Integrations.parse(
                    "discord_thread",
                    platformJson.parseToJsonElement(
                        """{"id":"interaction-6","type":2,"token":"tok","channel_id":"999","data":{"name":"ask"}}""",
                    ).jsonObject,
                )
                val config = fixture.service.createConfig(
                    fixture.owner, fixture.project,
                    """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""",
                    "json",
                )
                val launched = runBlocking {
                    fixture.runtime.launch(
                        fixture.owner, fixture.project, config.str("id"), null, "",
                        parsed.actor,
                        parsed.thread?.let { JsonObject(it + ("integration_id" to kotlinx.serialization.json.JsonPrimitive(discord.id))) },
                    )
                }
                val agent = fixture.store.get("agent", launched.str("id")!!)!!
                runBlocking { fixture.runtime.postIntegration(discord, "slash-reply", agent) }
                assertTrue(fake.discordBody.get().contains("slash-reply"), fake.discordBody.get())
                assertFalse(fake.discordBody.get().contains("stale-msg"), fake.discordBody.get())
                assertFalse(fake.discordBody.get().contains("message_reference"), fake.discordBody.get())

                val github = fixture.configured("reviews", "github_pr", jsonOf(
                    "secret_id" to fixture.tokenSecret("github-token", fake.host),
                    "owner" to "acme",
                    "repo" to "app",
                    "issue_number" to "7",
                    "api_base" to fake.base,
                ))
                val push = Integrations.parse(
                    "github_pr",
                    platformJson.parseToJsonElement(
                        """{"repository":{"name":"other","owner":{"login":"fork"}},"sender":{"login":"octo"}}""",
                    ).jsonObject,
                )
                val githubLaunch = runBlocking {
                    fixture.runtime.launch(
                        fixture.owner, fixture.project, config.str("id"), null, "",
                        push.actor,
                        push.thread?.let { JsonObject(it + ("integration_id" to kotlinx.serialization.json.JsonPrimitive(github.id))) },
                    )
                }
                val githubAgent = fixture.store.get("agent", githubLaunch.str("id")!!)!!
                val missingIssue = assertFailsWith<PlatformException> {
                    runBlocking { fixture.runtime.postIntegration(github, "should-not-comment", githubAgent) }
                }
                assertEquals(400, missingIssue.status)
                assertEquals("", fake.githubPath.get())
            }
        }
    }

    @Test fun selfAuthoredIntegrationEventsAreDetected() {
        assertTrue(
            Integrations.isSelfAuthored(
                "slack_thread",
                platformJson.parseToJsonElement("""{"event":{"text":"bot reply","bot_id":"B1","subtype":"bot_message"}}""").jsonObject,
                jsonOf(),
            ),
        )
        assertTrue(
            Integrations.isSelfAuthored(
                "discord_thread",
                platformJson.parseToJsonElement("""{"content":"bot reply","author":{"id":"D9","username":"bot","bot":true}}""").jsonObject,
                jsonOf(),
            ),
        )
        assertTrue(
            Integrations.isSelfAuthored(
                "github_pr",
                platformJson.parseToJsonElement("""{"comment":{"body":"pat reply"},"sender":{"login":"release-bot","type":"User"}}""").jsonObject,
                jsonOf("account_login" to "release-bot"),
            ),
        )
        assertFalse(
            Integrations.isSelfAuthored(
                "github_pr",
                platformJson.parseToJsonElement("""{"comment":{"body":"human"},"sender":{"login":"octo","type":"User"}}""").jsonObject,
                jsonOf("account_login" to "release-bot"),
            ),
        )
    }

    @Test fun threadContextIsBoundToSourceIntegration() {
        FakeProvider().use { fake ->
            withRuntime("outbound-cross-int", allowPrivate = true) { fixture ->
                val source = fixture.configured("slackbot", "slack_thread", jsonOf(
                    "secret_id" to fixture.tokenSecret("slack-bot-token", fake.host),
                    "channel" to "C123",
                    "api_base" to fake.base,
                ))
                val other = fixture.configured("slacktwo", "slack_thread", jsonOf(
                    "secret_id" to fixture.tokenSecret("slack-bot-token", fake.host),
                    "channel" to "C999",
                    "api_base" to fake.base,
                ))
                val parsed = Integrations.parse(
                    "slack_thread",
                    platformJson.parseToJsonElement("""{"event":{"text":"from slack","user":"U9","channel":"C123","thread_ts":"111.000"}}""").jsonObject,
                )
                val config = fixture.service.createConfig(
                    fixture.owner, fixture.project,
                    """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""",
                    "json",
                )
                val launched = runBlocking {
                    fixture.runtime.launch(
                        fixture.owner, fixture.project, config.str("id"), null, "",
                        parsed.actor,
                        parsed.thread?.let { JsonObject(it + ("integration_id" to kotlinx.serialization.json.JsonPrimitive(source.id))) },
                    )
                }
                val agent = fixture.store.get("agent", launched.str("id")!!)!!
                runBlocking { fixture.runtime.postIntegration(other, "cross", agent) }
                assertTrue(fake.slackBody.get().contains("C999"), fake.slackBody.get())
                assertFalse(fake.slackBody.get().contains("111.000"), fake.slackBody.get())
            }
        }
    }
}

private fun assertDelivered(fixture: OutboundFixture, integration: Record, text: String) {
    val result = runBlocking { fixture.runtime.postIntegration(integration, text) }
    val payload = platformJson.parseToJsonElement(result).jsonObject
    assertEquals(true, payload.bool("delivered"))
    assertTrue(fixture.store.events(integration.id).any { it.second.str("event_kind") == "integration_post" })
}

private class FakeProvider(private val status: Int = 200) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val host: String = "127.0.0.1"
    val base: String
    val hits = AtomicInteger()
    val slackBody = AtomicReference("")
    val slackAuth = AtomicReference("")
    val discordBody = AtomicReference("")
    val discordAuth = AtomicReference("")
    val discordUa = AtomicReference("")
    val githubBody = AtomicReference("")
    val githubAuth = AtomicReference("")
    val githubUa = AtomicReference("")
    val githubPath = AtomicReference("")
    val customBody = AtomicReference("")
    val customSig = AtomicReference("")

    init {
        server.createContext("/api/chat.postMessage") { exchange ->
            hits.incrementAndGet()
            slackAuth.set(exchange.requestHeaders.getFirst("Authorization").orEmpty())
            slackBody.set(exchange.requestBody.readBytes().decodeToString())
            respond(exchange, if (status in 200..299) """{"ok":true}""" else """{"ok":false}""")
        }
        server.createContext("/api/v10/channels/999/messages") { exchange ->
            hits.incrementAndGet()
            discordAuth.set(exchange.requestHeaders.getFirst("Authorization").orEmpty())
            discordUa.set(exchange.requestHeaders.getFirst("User-Agent").orEmpty())
            discordBody.set(exchange.requestBody.readBytes().decodeToString())
            respond(exchange, """{"id":"msg"}""")
        }
        server.createContext("/repos/acme/app/issues/7/comments") { exchange ->
            hits.incrementAndGet()
            githubPath.set(exchange.requestURI.path)
            githubAuth.set(exchange.requestHeaders.getFirst("Authorization").orEmpty())
            githubUa.set(exchange.requestHeaders.getFirst("User-Agent").orEmpty())
            githubBody.set(exchange.requestBody.readBytes().decodeToString())
            respond(exchange, """{"id":1}""", if (status in 200..299) 201 else status)
        }
        server.createContext("/repos/acme/app/issues/99/comments") { exchange ->
            hits.incrementAndGet()
            githubPath.set(exchange.requestURI.path)
            githubBody.set(exchange.requestBody.readBytes().decodeToString())
            respond(exchange, """{"id":99}""", 201)
        }
        server.createContext("/custom") { exchange ->
            hits.incrementAndGet()
            customSig.set(exchange.requestHeaders.getFirst("Webhook-Signature").orEmpty())
            customBody.set(exchange.requestBody.readBytes().decodeToString())
            respond(exchange, """{"ok":true}""")
        }
        server.start()
        base = "http://127.0.0.1:${server.address.port}"
    }

    private fun respond(exchange: com.sun.net.httpserver.HttpExchange, body: String, code: Int = status) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    override fun close() {
        server.stop(0)
    }
}

private class OutboundFixture(
    val store: PlatformStore,
    val sessions: SqliteDurableStore,
    val service: PlatformService,
    val runtime: PlatformRuntime,
    val owner: Principal,
    val project: String,
) : AutoCloseable {
    fun tokenSecret(value: String, host: String): String {
        val secret = service.createSecret(owner, "token", value, allowedHosts = listOf(host))
        service.grant(owner, "secret", secret.str("id")!!, project)
        return secret.str("id")!!
    }

    fun configured(name: String, kind: String, settings: JsonObject): Record {
        val created = service.createIntegration(owner, project, name, kind, settings)
        return store.get("integration", created.str("id")!!)!!
    }

    override fun close() {
        runtime.close()
        sessions.close()
        store.close()
    }
}

private fun withRuntime(prefix: String, allowPrivate: Boolean, block: (OutboundFixture) -> Unit) {
    val dir = Files.createTempDirectory(prefix)
    val store = PlatformStore.open(dir.resolve("platform.db"))
    val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
    val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, allowPrivate)
    val runtime = PlatformRuntime(service, sessions, HttpFetch(allowPrivate), ModelStream { _, _ ->
        Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
    })
    val boot = service.bootstrap("owner@example.com", "password", "acme")
    val owner = service.authenticate("Bearer ${boot.str("token")}")
    OutboundFixture(store, sessions, service, runtime, owner, boot.str("project_id")!!).use(block)
}
