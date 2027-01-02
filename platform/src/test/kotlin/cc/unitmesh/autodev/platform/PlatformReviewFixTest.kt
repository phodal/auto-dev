package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelRequest
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.ToolCall
import cc.unitmesh.autodev.ai.Transcript
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PlatformReviewFixTest {
    @Test fun yamlFlowQuotedAndPermissionDefaults() {
        val compiled = compileAgentConfig(parseConfigSource(
            """
            instruction: 'Don''t modify files'
            model:
              provider_config: local
              name: faux-1
            tools:
              web_fetch: {permission: always_deny}
            skills:
              - "code: review"
            """.trimIndent(),
            "yaml",
        ))
        assertEquals("Don't modify files", compiled.instruction)
        assertEquals("always_deny", compiled.tools.getValue("web_fetch").permission)
        assertEquals(listOf("code: review"), compiled.skills)
        assertFailsWith<IllegalArgumentException> {
            compileAgentConfig(parseConfigSource("""{"instruction":"x"}""", "json"))
        }
        assertFailsWith<IllegalArgumentException> {
            compileAgentConfig(parseConfigSource("""{"instruction":"x","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":"always_deny"}}""", "json"))
        }
    }

    @Test fun cronValidationAndLeapDay() {
        assertFailsWith<IllegalArgumentException> { nextCron("60 * * * *", "UTC") }
        assertFailsWith<IllegalArgumentException> { nextCron("*/1/0 * * * *", "UTC") }
        val from = Instant.parse("2027-01-02T00:00:00Z").toEpochMilli()
        val next = nextCron("0 0 29 2 *", "UTC", from)
        assertEquals("2028-02-29T00:00:00Z", Instant.ofEpochMilli(next).toString())
    }

    @Test fun uniqueLocalIpv6IsPrivate() {
        assertFailsWith<IllegalArgumentException> { UrlPolicy.checkPublicHttp("http://[fd00::1]/") }
        assertFailsWith<IllegalArgumentException> { UrlPolicy.checkPublicHttp("http://[fc00::1]/") }
    }

    @Test fun invitationReplayAndOrgToken() {
        val dir = Files.createTempDirectory("autodev-review-org")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val boot = service.bootstrap("owner@example.com", "password", "acme")
        val owner = service.authenticate("Bearer ${boot.str("token")}")
        val second = service.createOrg(owner, "other")
        assertTrue(!second.str("token").isNullOrBlank())
        val switched = service.authenticate("Bearer ${second.str("token")}")
        assertEquals(second.str("id"), switched.orgId)

        val invite = service.invite(owner, "new@example.com", "admin")
        val redeemed = service.redeemInvite(invite.str("id")!!, "password")
        assertEquals("admin", redeemed.str("role"))
        assertFailsWith<PlatformException> { service.redeemInvite(invite.str("id")!!, "password") }
        val member = service.authenticate("Bearer ${redeemed.str("token")}")
        val demote = service.invite(owner, "new@example.com", "member")
        service.acceptInvite(member, demote.str("id")!!)
        assertFailsWith<PlatformException> { service.acceptInvite(member, invite.str("id")!!) }
        store.close()
    }

    @Test fun disabledMachineCannotHeartbeat() {
        val dir = Files.createTempDirectory("autodev-review-machine")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val boot = service.bootstrap("owner@example.com", "password", "acme")
        val owner = service.authenticate("Bearer ${boot.str("token")}")
        val machine = service.createMachine(owner, "box")
        service.disableMachine(owner, machine.str("id")!!)
        val failure = assertFailsWith<PlatformException> { service.authenticateMachine(machine.str("token")!!) }
        assertEquals(409, failure.status)
        store.close()
    }

    @Test fun bedrockIncludesSystemToolsAndToolResults() {
        val model = Model(buildJsonObject {
            put("id", "faux")
            put("provider", "bedrock")
            put("api", "bedrock-converse")
        })
        val tools = Transcript.initial("Follow the instruction", listOf(
            cc.unitmesh.autodev.ai.ToolDeclaration("read", "Read a file", buildJsonObject { put("type", "object") }),
        ))!!
        val call = ToolCall("call-1", "read", buildJsonObject { put("path", "README.md") })
        val request = ModelRequest(
            model,
            listOf(
                tools,
                Message.user("read it"),
                Message.assistant(model, listOf(call.fields)),
                Message(buildJsonObject {
                    put("role", "toolResult")
                    put("toolCallId", "call-1")
                    put("toolName", "read")
                    put("content", kotlinx.serialization.json.JsonArray(listOf(cc.unitmesh.autodev.ai.textBlock("ok"))))
                }),
            ),
            AbortSignal(),
        )
        val body = converseBody(request)
        assertEquals("Follow the instruction", body["system"]!!.jsonArray.single().jsonObject.str("text"))
        assertTrue(body["toolConfig"]!!.jsonObject["tools"]!!.jsonArray.isNotEmpty())
        val messages = body["messages"]!!.jsonArray
        assertTrue(messages.any { it.jsonObject["content"]!!.jsonArray.any { block -> "toolUse" in block.jsonObject } })
        assertTrue(messages.any { it.jsonObject["content"]!!.jsonArray.any { block -> "toolResult" in block.jsonObject } })
        val decoded = decodeConverse(
            request,
            platformJson.parseToJsonElement(
                """{"stopReason":"tool_use","output":{"message":{"content":[{"toolUse":{"toolUseId":"call-2","name":"read","input":{"path":"A"}}}]}}}""",
            ).jsonObject,
        )
        assertEquals("toolUse", decoded.stopReason?.wire)
        assertEquals("call-2", decoded.calls.single().id)
    }

    @Test fun integrationPostDeliversToLocalFake() {
        val dir = Files.createTempDirectory("autodev-review-integration-post")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { _, _ ->
            Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
        })
        val boot = service.bootstrap("owner@example.com", "password", "acme")
        val owner = service.authenticate("Bearer ${boot.str("token")}")
        val received = java.util.concurrent.atomic.AtomicReference("")
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/chat.postMessage") { exchange ->
            received.set(exchange.requestBody.readBytes().decodeToString())
            val body = """{"ok":true}"""
            exchange.sendResponseHeaders(200, body.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        try {
            val secret = service.createSecret(owner, "slack", "slack-bot-token", allowedHosts = listOf("127.0.0.1"))
            service.grant(owner, "secret", secret.str("id")!!, boot.str("project_id")!!)
            val created = service.createIntegration(
                owner,
                boot.str("project_id")!!,
                "slackbot",
                "slack_thread",
                jsonOf(
                    "signing_secret" to "slack-secret",
                    "secret_id" to secret.str("id"),
                    "channel" to "C123",
                    "api_base" to "http://127.0.0.1:${server.address.port}",
                ),
            )
            val integration = store.get("integration", created.str("id")!!)!!
            val result = kotlinx.coroutines.runBlocking { runtime.postIntegration(integration, "hello") }
            assertTrue(result.contains("delivered"))
            assertTrue(received.get().contains("hello"))
            assertTrue(store.events(integration.id).any { it.second.str("event_kind") == "integration_post" })
            assertTrue(store.events(integration.id).none { it.second.toString().contains("slack-bot-token") })
        } finally {
            server.stop(0)
            runtime.close()
            sessions.close()
            store.close()
        }
    }

    @Test fun cronTransientOfflineDoesNotDisableAndPermanentErrorsDo() {
        val dir = Files.createTempDirectory("autodev-review-cron")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { _, _ ->
            Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
        })
        val boot = service.bootstrap("owner@example.com", "password", "acme")
        val owner = service.authenticate("Bearer ${boot.str("token")}")
        val project = boot.str("project_id")!!
        val machine = service.createMachine(owner, "cron-box")
        service.grant(owner, "machine", machine.str("id")!!, project)
        service.machines.heartbeat(machine.str("id")!!)
        val config = service.createConfig(
            owner, project,
            """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"machine_sources":[{"machine_name":"cron-box"}]}""",
            "json",
        )
        val agent = kotlinx.coroutines.runBlocking {
            runtime.launch(owner, project, config.str("id"), null, "")
        }
        service.machines.markOffline(machine.str("id")!!)
        val cron = service.createCron(owner, project, "* * * * *", "UTC", null, agent.str("id"), "tick")
        store.put("cron", cron.str("id")!!, JsonObject(store.get("cron", cron.str("id")!!)!!.data + ("next_run_at" to JsonPrimitive(1))), owner.orgId, project)
        kotlinx.coroutines.runBlocking { Maintenance(service, runtime, HttpFetch(true)).runOnce() }
        val afterTransient = store.get("cron", cron.str("id")!!)!!.data
        assertEquals(true, afterTransient.bool("enabled") != false)
        assertTrue(afterTransient.str("last_error").orEmpty().contains("offline") || afterTransient.str("last_error").orEmpty().isNotBlank())

        store.delete("agent", agent.str("id")!!)
        store.put("cron", cron.str("id")!!, JsonObject(store.get("cron", cron.str("id")!!)!!.data + ("next_run_at" to JsonPrimitive(1))), owner.orgId, project)
        kotlinx.coroutines.runBlocking { Maintenance(service, runtime, HttpFetch(true)).runOnce() }
        assertEquals(false, store.get("cron", cron.str("id")!!)!!.data.bool("enabled"))
        runtime.close()
        sessions.close()
        store.close()
    }

    @Test fun maintenanceLoopPropagatesCancellation() {
        val dir = Files.createTempDirectory("autodev-review-cancel-loop")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { _, _ ->
            Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
        })
        kotlinx.coroutines.runBlocking {
            val job = launch { Maintenance(service, runtime, HttpFetch(true)).run(20) }
            delay(40)
            withTimeout(1_000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
        }
        runtime.close()
        sessions.close()
        store.close()
    }

    @Test fun sharedAddressSpaceIsPrivate() {
        assertFailsWith<IllegalArgumentException> { UrlPolicy.checkPublicHttp("http://100.64.0.1/") }
        assertFailsWith<IllegalArgumentException> { UrlPolicy.checkPublicHttp("http://100.127.255.254/") }
    }

    @Test fun malformedPermissionIsRejected() {
        assertFailsWith<IllegalArgumentException> {
            compileAgentConfig(parseConfigSource(
                """{"instruction":"x","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{"permission":{"mode":true}}}}""",
                "json",
            ))
        }
    }

    @Test fun malformedCapabilityTypesAreRejected() {
        val failure = assertFailsWith<PlatformException> {
            parseRequiredCapabilities(jsonOf("history_recovery" to "true"))
        }
        assertEquals(400, failure.status)
    }

    @Test fun yamlKeepsEscapedQuotes() {
        val compiled = compileAgentConfig(parseConfigSource(
            """
            instruction: "keep \"quoted\" text # not a comment"
            model:
              provider_config: local
              name: faux-1
            """.trimIndent(),
            "yaml",
        ))
        assertEquals("keep \"quoted\" text # not a comment", compiled.instruction)
    }

    @Test fun localShellCanBeDisabled() {
        val dir = Files.createTempDirectory("autodev-review-local-shell")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true, false)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { _, _ ->
            Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
        })
        val boot = service.bootstrap("owner@example.com", "password", "acme")
        val owner = service.authenticate("Bearer ${boot.str("token")}")
        val config = service.createConfig(
            owner,
            boot.str("project_id")!!,
            """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"run_command":{"permission":{"mode":"always_allow"}}}}""",
            "json",
        )
        val launched = kotlinx.coroutines.runBlocking {
            runtime.launch(owner, boot.str("project_id")!!, config.str("id"), null, "hi")
        }
        val agent = store.get("agent", launched.str("id")!!)!!
        val failure = assertFailsWith<PlatformException> {
            kotlinx.coroutines.runBlocking { runtime.runCommand(agent, jsonOf("command" to "id", "wait_ms" to 0)) }
        }
        assertEquals(403, failure.status)
        runtime.close()
        sessions.close()
        store.close()
    }

    @Test fun bedrockRejectsCleartextRemoteEndpoints() {
        val stream = BedrockConverse("AKIAEXAMPLE", "secret", "us-east-1")
        val model = Model(buildJsonObject {
            put("id", "faux")
            put("provider", "bedrock")
            put("api", "bedrock-converse")
            put("baseUrl", "http://example.com/model/faux/converse")
        })
        assertFailsWith<IllegalArgumentException> {
            kotlinx.coroutines.runBlocking {
                stream.stream(ModelRequest(model, listOf(Message.user("hi")), AbortSignal())) {}
            }
        }
        stream.close()
    }

    @Test fun bedrockGroupsToolResultsFromOneTurn() {
        val model = Model(buildJsonObject {
            put("id", "faux")
            put("provider", "bedrock")
            put("api", "bedrock-converse")
        })
        val first = ToolCall("call-1", "read", buildJsonObject { put("path", "A") })
        val second = ToolCall("call-2", "read", buildJsonObject { put("path", "B") })
        val request = ModelRequest(
            model,
            listOf(
                Message.user("read both"),
                Message.assistant(model, listOf(first.fields, second.fields)),
                Message(buildJsonObject {
                    put("role", "toolResult")
                    put("toolCallId", "call-1")
                    put("content", kotlinx.serialization.json.JsonArray(listOf(textBlock("a"))))
                }),
                Message(buildJsonObject {
                    put("role", "toolResult")
                    put("toolCallId", "call-2")
                    put("content", kotlinx.serialization.json.JsonArray(listOf(textBlock("b"))))
                }),
            ),
            AbortSignal(),
        )
        val messages = converseBody(request)["messages"]!!.jsonArray
        val toolUsers = messages.filter { message ->
            message.jsonObject["content"]!!.jsonArray.any { "toolResult" in it.jsonObject }
        }
        assertEquals(1, toolUsers.size)
        assertEquals(2, toolUsers.single().jsonObject["content"]!!.jsonArray.size)
    }
}

private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.content
