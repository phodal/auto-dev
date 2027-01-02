package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelRequest
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.utils.io.readUTF8Line
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlatformRemainingTest {
    @Test fun cronUsesExpressionAndTimezone() {
        val mondayNine = Instant.parse("2027-01-04T08:00:00Z").toEpochMilli()
        val next = nextCron("0 9 * * 1-5", "UTC", mondayNine)
        assertEquals(Instant.parse("2027-01-04T09:00:00Z").toEpochMilli(), next)
        val afterFriday = Instant.parse("2027-01-08T10:00:00Z").toEpochMilli()
        val monday = Instant.ofEpochMilli(nextCron("0 9 * * 1-5", "UTC", afterFriday)).atZone(ZoneOffset.UTC)
        assertEquals(1, monday.dayOfWeek.value)
        assertEquals(9, monday.hour)
    }

    @Test fun personalKeysSkillsMcpFetchQueueBudgetAskAndIntegrations() = testApplication {
        val dir = Files.createTempDirectory("autodev-platform-remaining")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val model = Model("faux-1", "local", "openai-completions")
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { request, _ ->
            if (request.messages.none { it.role == "toolResult" } && request.messages.any { it.text.contains("please-fetch") }) {
                Message.assistant(model, listOf(buildJsonObject {
                    put("type", "toolCall"); put("id", "c1"); put("name", "web_fetch")
                    put("arguments", buildJsonObject { put("url", request.messages.last { it.role == "user" }.text.substringAfter("url=").substringBefore(" ")) })
                }), StopReason.TOOL_USE)
            } else {
                Message.assistant(model, listOf(textBlock("done")))
            }
        })
        application { platformApi(service, runtime) }
        val boot = platformJson.parseToJsonElement(
            client.post("/api/v1/bootstrap") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"owner@example.com","password":"password","org_name":"acme"}""")
            }.bodyAsText()
        ).jsonObject
        val token = boot.str("token")!!
        val org = boot.str("org_id")!!
        val project = boot.str("project_id")!!
        suspend fun authed(path: String, body: String? = null, bearer: String = token) = if (body == null) {
            client.get(path) { header(HttpHeaders.Authorization, "Bearer $bearer") }
        } else client.post(path) {
            header(HttpHeaders.Authorization, "Bearer $bearer")
            contentType(ContentType.Application.Json)
            setBody(body)
        }

        val personal = platformJson.parseToJsonElement(authed("/api/v1/me/api-keys", """{"name":"laptop"}""").bodyAsText()).jsonObject
        assertTrue(personal.str("token")!!.startsWith("adk_pat_"))
        assertEquals(HttpStatusCode.OK, authed("/api/v1/me", bearer = personal.str("token")!!).status)

        val skill = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/skills", """{"name":"review","description":"v1","body":"first"}""").bodyAsText()).jsonObject
        authed("/api/v1/orgs/$org/skills/${skill.str("id")}", """{"description":"v2","body":"second"}""")
        val revisions = authed("/api/v1/orgs/$org/skills/${skill.str("id")}/revisions").bodyAsText()
        assertTrue(revisions.contains("first") && revisions.contains("second"))

        val page = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        page.createContext("/page") { exchange ->
            val body = "hello-from-local-page"
            exchange.sendResponseHeaders(200, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        page.createContext("/search") { exchange ->
            val body = "result for query"
            exchange.sendResponseHeaders(200, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        val mcpAuth = AtomicReference("")
        page.createContext("/mcp") { exchange ->
            mcpAuth.set(exchange.requestHeaders.getFirst("Authorization").orEmpty())
            val request = exchange.requestBody.readBytes().decodeToString()
            val response = if (request.contains("tools/list")) {
                """{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"echo","description":"Echo"}]}}"""
            } else {
                """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"mcp-ok"}]}}"""
            }
            exchange.sendResponseHeaders(200, response.length.toLong())
            exchange.responseBody.use { it.write(response.toByteArray()) }
        }
        val otel = AtomicReference("")
        page.createContext("/otel") { exchange ->
            otel.set(exchange.requestBody.readBytes().decodeToString())
            exchange.sendResponseHeaders(200, 0)
            exchange.close()
        }
        page.start()
        authed("/api/v1/orgs/$org/otel-exporters", """{"endpoint":"http://127.0.0.1:${page.address.port}/otel"}""")

        val secret = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/secrets", """{"name":"mcp","value":"mcp-token","allowed_hosts":["127.0.0.1"]}""").bodyAsText()).jsonObject
        authed("/api/v1/orgs/$org/projects/$project/grants", """{"kind":"secret","resource_id":"${secret.str("id")}"}""")
        val config = platformJson.parseToJsonElement(
            authed(
                "/api/v1/orgs/$org/projects/$project/agent-configs",
                """{"source":${quote("""{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{"permission":{"mode":"always_ask"}},"web_search":{},"ask_question":{}},"mcp":{"docs":{"url":"http://127.0.0.1:${page.address.port}/mcp","auth":{"type":"bearer","secret_id":"${secret.str("id")}"}}}}""")},"source_format":"json"}""",
            ).bodyAsText()
        ).jsonObject
        val agent = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${config.str("id")}","message":"hello"}""").bodyAsText()
        ).jsonObject
        runtime.drainOnce()
        val agentRecord = store.get("agent", agent.str("id")!!)!!
        val compiled = compileAgentConfig(parseConfigSource(store.get("config", config.str("id")!!)!!.data.str("source")!!, "json"))
        val tools = PlatformTools(service, runtime, HttpFetch(true)).registrations(agentRecord, compiled)
        assertTrue(tools.any { it.tool.name == "mcp__docs__echo" })
        val mcpResult = tools.first { it.tool.name == "mcp__docs__echo" }.tool.execute("t", jsonOf("q" to "hi"), cc.unitmesh.autodev.ai.AbortSignal()) { }
        assertTrue(mcpResult.toString().contains("mcp-ok"))
        assertEquals("Bearer mcp-token", mcpAuth.get())

        val fetched = HttpFetch(true).get("http://127.0.0.1:${page.address.port}/page").second
        assertTrue(fetched.contains("hello-from-local-page"))
        val searchTools = PlatformTools(service, runtime, HttpFetch(true), "http://127.0.0.1:${page.address.port}/search")
            .registrations(agentRecord, compiled)
        val searchResult = searchTools.first { it.tool.name == "web_search" }.tool.execute("s", jsonOf("query" to "autodev"), cc.unitmesh.autodev.ai.AbortSignal()) { }
        assertTrue(searchResult.toString().contains("result for query"))
        val deferred = compileAgentConfig(parseConfigSource("""{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{"deferred":true},"tool_search":{}}}""", "json"))
        val visible = PlatformTools(service, runtime, HttpFetch(true)).registrations(agentRecord, deferred)
            .filter { it.tool.name == "tool_search" || deferred.tools[it.tool.name]?.deferred != true }
        assertTrue(visible.any { it.tool.name == "tool_search" })
        assertTrue(visible.none { it.tool.name == "web_fetch" })
        val searched = visible.first { it.tool.name == "tool_search" }.tool.execute("d", jsonOf("pattern" to "web_"), cc.unitmesh.autodev.ai.AbortSignal()) { }
        assertTrue(searched.toString().contains("web_fetch"))
        val oauthSecret = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/secrets", """{"name":"oauth","value":"{\"access_token\":\"oauth-token\"}","allowed_hosts":["127.0.0.1"]}""").bodyAsText()).jsonObject
        authed("/api/v1/orgs/$org/projects/$project/grants", """{"kind":"secret","resource_id":"${oauthSecret.str("id")}"}""")
        val oauthCompiled = compileAgentConfig(parseConfigSource("""{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"mcp":{"docs":{"url":"http://127.0.0.1:${page.address.port}/mcp","auth":{"type":"oauth","secret_id":"${oauthSecret.str("id")}"}}}}""", "json"))
        PlatformTools(service, runtime, HttpFetch(true)).registrations(agentRecord, oauthCompiled)
        assertEquals("Bearer oauth-token", mcpAuth.get())
        val firstEvents = authed("/api/v1/orgs/$org/projects/$project/agents/${agent.str("id")}/events").bodyAsText()
        val after = authed("/api/v1/orgs/$org/projects/$project/agents/${agent.str("id")}/events?after_sequence=1").bodyAsText()
        assertTrue(firstEvents.contains("agent_created"))
        assertTrue(firstEvents.contains("\"sequence\":1"))
        assertTrue(!after.contains("\"sequence\":1"))

        client.prepareGet("/api/v1/orgs/$org/projects/$project/agents/${agent.str("id")}/events/stream") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }.execute { response ->
            assertEquals(HttpStatusCode.OK, response.status)
            val channel = response.bodyAsChannel()
            val seen = StringBuilder()
            kotlinx.coroutines.withTimeout(5_000) {
                while (!seen.contains("agent_created")) {
                    seen.append(channel.readUTF8Line() ?: break).append('\n')
                }
            }
            assertTrue(seen.contains("agent_created"), seen.toString())
        }

        runtime.drainOnce()
        assertTrue(otel.get().contains("resourceSpans"))

        val later = System.currentTimeMillis() + 60_000
        authed("/api/v1/orgs/$org/projects/$project/agents/${agent.str("id")}/inputs", """{"request_id":"later1","text":"timed","deliver_at":$later}""")
        assertEquals("scheduled", store.get("input", "later1")!!.data.str("state"))
        authed("/api/v1/orgs/$org/projects/$project/agents/${agent.str("id")}/inputs/later1/cancel", "{}")
        assertEquals("canceled", store.get("input", "later1")!!.data.str("state"))

        val custom = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/integrations", """{"name":"custombot","kind":"custom","settings":{"signing_secret":"custom-secret"}}""").bodyAsText()
        ).jsonObject
        val customBody = """{"config":"${config.str("id")}","text":"from custom","actor":{"display_name":"Casey","provider":"custom","provider_user_id":"c1"}}"""
        val customEvent = client.post("/api/v1/orgs/$org/projects/$project/integrations/${custom.str("id")}/events") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header("X-Hub-Signature-256", "sha256=" + hmacSha256Hex("custom-secret", customBody))
            contentType(ContentType.Application.Json)
            setBody(customBody)
        }
        assertEquals(HttpStatusCode.OK, customEvent.status)

        val machine = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/machines", """{"name":"temp"}""").bodyAsText()).jsonObject
        authed("/api/v1/orgs/$org/machines/${machine.str("id")}/disable", "{}")
        assertEquals("disabled", store.get("machine", machine.str("id")!!)!!.data.str("lifecycle_state"))
        val provider = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/model-providers", """{"name":"locked","api":"openai-completions","base_url":"http://127.0.0.1:9/v1"}""").bodyAsText()
        ).jsonObject
        val locked = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agent-configs", """{"source":${quote("""{"instruction":"help","model":{"provider_config":"locked","name":"faux-1"}}""")},"source_format":"json"}""").bodyAsText()
        ).jsonObject
        assertEquals(HttpStatusCode.Forbidden, authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${locked.str("id")}"}""").status)
        authed("/api/v1/orgs/$org/projects/$project/grants", """{"kind":"provider","resource_id":"${provider.str("id")}"}""")
        assertTrue(compileAgentConfig(parseConfigSource("""{"instruction":"x","model":{"provider_config":"local","name":"faux-1"},"machine_sources":[{"machine_pool_name":"local-pool"}]}""", "json")).tools.containsKey("create_machine"))

        authed("/api/v1/orgs/$org/budgets", """{"scope":"org","scope_id":"$org","interval":"month","amount_usd":"0"}""")
        val blocked = authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${config.str("id")}"}""")
        assertEquals(HttpStatusCode.fromValue(402), blocked.status)

        val askConfig = platformJson.parseToJsonElement(
            authed(
                "/api/v1/orgs/$org/projects/$project/agent-configs",
                """{"source":${quote("""{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{"permission":{"mode":"always_allow"}}}}""")},"source_format":"json"}""",
            ).bodyAsText()
        ).jsonObject
        store.list("budget", org).forEach { store.delete("budget", it.id) }
        val askAgent = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${askConfig.str("id")}"}""").bodyAsText()
        ).jsonObject
        coroutineScope {
            authed(
                "/api/v1/orgs/$org/projects/$project/agents/${askAgent.str("id")}/inputs",
                """{"text":"please-fetch url=http://127.0.0.1:${page.address.port}/page "}""",
            )
            runtime.drainOnce()
        }
        val askStatus = runtime.supervisor.status(askAgent.str("id")!!, boot.str("user_id")!!, store.list("input", projectId = project).last { it.data.str("agent_id") == askAgent.str("id") }.id)
        assertEquals("done", askStatus?.answer)
        assertTrue(store.list("interaction", projectId = project).none { it.data.str("agent_id") == askAgent.str("id") && it.data.str("tool") == "web_fetch" })

        page.stop(0)
        runtime.close()
        store.close()
    }

    @Test fun alwaysDenyBlocksTheTool() = testApplication {
        val dir = Files.createTempDirectory("autodev-platform-deny")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val model = Model("faux-1", "local", "openai-completions")
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { request: ModelRequest, _ ->
            if (request.messages.none { it.role == "toolResult" }) {
                Message.assistant(model, listOf(buildJsonObject {
                    put("type", "toolCall"); put("id", "c1"); put("name", "get_current_time"); put("arguments", buildJsonObject { })
                }), StopReason.TOOL_USE)
            } else Message.assistant(model, listOf(textBlock(request.messages.last { it.role == "toolResult" }.text)))
        })
        application { platformApi(service, runtime) }
        val boot = platformJson.parseToJsonElement(
            client.post("/api/v1/bootstrap") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"owner@example.com","password":"password","org_name":"acme"}""")
            }.bodyAsText()
        ).jsonObject
        val token = boot.str("token")!!
        val org = boot.str("org_id")!!
        val project = boot.str("project_id")!!
        val config = platformJson.parseToJsonElement(
            client.post("/api/v1/orgs/$org/projects/$project/agent-configs") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"source":${quote("""{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"get_current_time":{"permission":{"mode":"always_deny"}}}}""")},"source_format":"json"}""")
            }.bodyAsText()
        ).jsonObject
        val agent = platformJson.parseToJsonElement(
            client.post("/api/v1/orgs/$org/projects/$project/agents") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"config":"${config.str("id")}"}""")
            }.bodyAsText()
        ).jsonObject
        client.post("/api/v1/orgs/$org/projects/$project/agents/${agent.str("id")}/inputs") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"request_id":"deny1","text":"what time"}""")
        }
        runtime.drainOnce()
        val status = runtime.supervisor.status(agent.str("id")!!, boot.str("user_id")!!, "deny1")
        assertTrue(status?.answer?.contains("denied") == true || status?.answer?.contains("Deny") == true)
        assertTrue(store.list("interaction", projectId = project).isEmpty())
        runtime.close()
        store.close()
    }

    @Test fun alwaysAskOpensAnInteraction() = testApplication {
        val dir = Files.createTempDirectory("autodev-platform-ask")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val model = Model("faux-1", "local", "openai-completions")
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { request: ModelRequest, _ ->
            if (request.messages.none { it.role == "toolResult" }) {
                Message.assistant(model, listOf(buildJsonObject {
                    put("type", "toolCall"); put("id", "c1"); put("name", "get_current_time"); put("arguments", buildJsonObject { })
                }), StopReason.TOOL_USE)
            } else Message.assistant(model, listOf(textBlock("approved-run")))
        })
        application { platformApi(service, runtime) }
        val boot = platformJson.parseToJsonElement(
            client.post("/api/v1/bootstrap") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"owner@example.com","password":"password","org_name":"acme"}""")
            }.bodyAsText()
        ).jsonObject
        val token = boot.str("token")!!
        val org = boot.str("org_id")!!
        val project = boot.str("project_id")!!
        val config = platformJson.parseToJsonElement(
            client.post("/api/v1/orgs/$org/projects/$project/agent-configs") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"source":${quote("""{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"get_current_time":{"permission":{"mode":"always_ask"}}}}""")},"source_format":"json"}""")
            }.bodyAsText()
        ).jsonObject
        val agent = platformJson.parseToJsonElement(
            client.post("/api/v1/orgs/$org/projects/$project/agents") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"config":"${config.str("id")}","message":"what time"}""")
            }.bodyAsText()
        ).jsonObject
        coroutineScope {
            val drain = async(kotlinx.coroutines.Dispatchers.Default) { runtime.drainOnce() }
            waitUntil(3_000) { store.list("interaction", projectId = project).any { it.data.str("state") == "open" } }
            val interaction = store.list("interaction", projectId = project).first { it.data.str("state") == "open" }
            client.post("/api/v1/orgs/$org/projects/$project/interactions/${interaction.id}/resolve") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"approved":true}""")
            }
            drain.await()
            runtime.drainOnce()
        }
        assertEquals("resolved", store.list("interaction", projectId = project).first().data.str("state"))
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/orgs/$org/projects/$project/agents/${agent.str("id")}/events") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }.status)
        runtime.close()
        store.close()
    }

    @Test fun cliLoginAndLaunchAgainstLocalServer() {
        val dir = Files.createTempDirectory("autodev-platform-cli")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { _, _ ->
            Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
        })
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { platformApi(service, runtime) }
        server.start(wait = false)
        val port = kotlinx.coroutines.runBlocking { server.engine.resolvedConnectors().single().port }
        val previousHome = System.getProperty("user.home")
        try {
            System.setProperty("user.home", dir.toString())
            kotlinx.coroutines.runBlocking {
                clientBootstrap(port)
                platformCli(listOf("login", "http://127.0.0.1:$port", "owner@example.com", "password"))
                val agentFile = dir.resolve("agent.json")
                Files.writeString(agentFile, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
                platformCli(listOf("launch", agentFile.toString(), "hi"))
            }
            assertTrue(Files.readString(dir.resolve(".autodev4").resolve("platform-cli.json")).contains("token"))
        } finally {
            System.setProperty("user.home", previousHome)
            server.stop(100, 1_000)
            runtime.close()
            store.close()
        }
    }

    @Test fun bedrockSignsConverseRequests() {
        val seen = AtomicReference("")
        val server = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/model/faux/converse") { exchange ->
            seen.set(exchange.requestHeaders.getFirst("Authorization").orEmpty())
            val body = """{"output":{"message":{"content":[{"text":"bedrock-ok"}]}}}"""
            exchange.sendResponseHeaders(200, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        val stream = BedrockConverse("AKIAEXAMPLE", "secret", "us-east-1")
        val model = Model(buildJsonObject {
            put("id", "faux")
            put("provider", "bedrock")
            put("api", "bedrock-converse")
            put("baseUrl", "http://127.0.0.1:${server.address.port}/model/faux/converse")
        })
        val answer = kotlinx.coroutines.runBlocking {
            stream.stream(ModelRequest(model, listOf(Message.user("hi")), cc.unitmesh.autodev.ai.AbortSignal())) {}
        }
        server.stop(0)
        stream.close()
        assertEquals("bedrock-ok", answer.text)
        assertTrue(seen.get().startsWith("AWS4-HMAC-SHA256"))
        assertTrue(!seen.get().contains("secret"))
    }
}

private fun quote(value: String) = platformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive(value))

private suspend fun clientBootstrap(port: Int) {
    val client = io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO)
    client.post("http://127.0.0.1:$port/api/v1/bootstrap") {
        contentType(ContentType.Application.Json)
        setBody("""{"email":"owner@example.com","password":"password","org_name":"acme"}""")
    }
    client.close()
}
