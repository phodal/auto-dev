package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlatformPartCFollowupTest {
    @Test fun multiCallTurnCostSumsEveryModelCall() {
        val model = Model("faux-1", "local", "openai-completions")
        withFollowupRuntime(
            "part-c-multicall",
            stream = ModelStream { request, _ ->
                val usage = buildJsonObject {
                    put("input", 100)
                    put("output", 50)
                    put("totalTokens", 150)
                }
                if (request.messages.none { it.role == "toolResult" }) {
                    Message.assistant(
                        model,
                        listOf(buildJsonObject {
                            put("type", "toolCall"); put("id", "c1"); put("name", "get_current_time")
                            put("arguments", buildJsonObject { })
                        }),
                        StopReason.TOOL_USE,
                        usage,
                    )
                } else {
                    Message.assistant(model, listOf(textBlock("done")), usage = usage)
                }
            },
        ) { fixture ->
            fixture.service.createBudget(fixture.owner, "project", fixture.project, "month", "10")
            val agent = launchFollowupAgent(
                fixture,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"get_current_time":{}}}""",
            )
            runBlocking {
                fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-multi", "hello", "enqueue")
                fixture.runtime.drainOnce()
            }
            val usage = fixture.store.get("usage", "usage-$agent")!!.data.str("amount")!!.toDouble()
            val lastCallOnly = 150 / 1_000_000.0
            val bothCalls = 300 / 1_000_000.0
            assertTrue(usage > lastCallOnly + 1e-12, "usage $usage still looks like last-call-only billing")
            assertEquals(bothCalls, usage, 1e-9)
            val budget = fixture.store.list("budget", fixture.owner.orgId).first { it.data.str("scope_id") == fixture.project }
            assertEquals(bothCalls, budget.data.str("usage")!!.toDouble(), 1e-9)
            val input = fixture.store.get("input", "req-multi")!!
            assertEquals(bothCalls, input.data.str("actual_cost")!!.toDouble(), 1e-9)
        }
    }

    @Test fun webFetchRejectsWritesAndWebRequestIsWriteEffect() {
        val hits = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/page") { exchange ->
            hits.incrementAndGet()
            val body = "method=${exchange.requestMethod}"
            exchange.sendResponseHeaders(200, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        try {
            withFollowupRuntime("part-c-web") { fixture ->
                val agent = launchFollowupAgent(
                    fixture,
                    """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{},"web_request":{}}}""",
                )
                val record = fixture.store.get("agent", agent)!!
                val compiled = compileAgentConfig(
                    parseConfigSource(fixture.store.get("config", record.data.str("config_id")!!)!!.data.str("source")!!, "json"),
                )
                val tools = runBlocking {
                    PlatformTools(fixture.service, fixture.runtime, HttpFetch(true)).registrations(record, compiled)
                }.associateBy { it.tool.name }
                assertEquals(Effect.READ, tools.getValue("web_fetch").effect)
                assertEquals(Effect.WRITE, tools.getValue("web_request").effect)
                val url = "http://127.0.0.1:${server.address.port}/page"
                val fetched = runBlocking {
                    tools.getValue("web_fetch").tool.execute("g", jsonOf("url" to url, "method" to "GET"), AbortSignal()) { }
                }
                assertTrue(fetched.toString().contains("method=GET"), fetched.toString())
                val rejected = assertFailsWith<IllegalStateException> {
                    runBlocking {
                        tools.getValue("web_fetch").tool.execute(
                            "p", jsonOf("url" to url, "method" to "POST", "body" to "mutate"), AbortSignal(),
                        ) { }
                    }
                }
                assertTrue(rejected.message!!.contains("GET or HEAD"))
                val posted = runBlocking {
                    tools.getValue("web_request").tool.execute(
                        "w", jsonOf("url" to url, "method" to "POST", "body" to "mutate"), AbortSignal(),
                    ) { }
                }
                assertTrue(posted.toString().contains("method=POST"), posted.toString())
                assertEquals(2, hits.get())
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun mcpHonorsAgentEgressAllowlist() {
        val hits = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/mcp") { exchange ->
            hits.incrementAndGet()
            val response = """{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"echo","description":"Echo"}]}}"""
            exchange.sendResponseHeaders(200, response.length.toLong())
            exchange.responseBody.use { it.write(response.toByteArray()) }
        }
        server.start()
        try {
            withFollowupRuntime("part-c-mcp") { fixture ->
                val agent = launchFollowupAgent(
                    fixture,
                    """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"egress":{"allowed_hosts":["allowed.example"]},"mcp":{"docs":{"url":"http://127.0.0.1:${server.address.port}/mcp"}}}""",
                )
                val record = fixture.store.get("agent", agent)!!
                val compiled = compileAgentConfig(
                    parseConfigSource(fixture.store.get("config", record.data.str("config_id")!!)!!.data.str("source")!!, "json"),
                )
                val tools = runBlocking {
                    PlatformTools(fixture.service, fixture.runtime, HttpFetch(true)).registrations(record, compiled)
                }
                assertEquals(0, hits.get(), "tools/list must not contact a host outside egress.allowed_hosts")
                val proxy = tools.first { it.tool.name.startsWith("mcp__docs__") }
                val denied = assertFailsWith<PlatformException> {
                    runBlocking { proxy.tool.execute("m", jsonOf("q" to "hi"), AbortSignal()) { } }
                }
                assertEquals(403, denied.status)
                assertEquals(0, hits.get())
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun urlPlaceholdersInjectWithoutChangingHost() {
        val seen = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/ok") { exchange ->
            seen += exchange.requestURI.toString()
            val body = "got=${exchange.requestURI.query}"
            exchange.sendResponseHeaders(200, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        try {
            withFollowupRuntime("part-c-placeholder") { fixture ->
                val secret = fixture.service.createSecret(
                    fixture.owner, "api", "super-secret-token", allowedHosts = listOf("127.0.0.1"),
                )
                fixture.service.grant(fixture.owner, "secret", secret.str("id")!!, fixture.project)
                val agent = launchFollowupAgent(
                    fixture,
                    """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{}}}""",
                )
                val record = fixture.store.get("agent", agent)!!
                val placeholder = placeholder(secret.str("id")!!)
                val fetched = runBlocking {
                    fixture.runtime.fetchForAgent(
                        record, "http://127.0.0.1:${server.address.port}/ok?key=$placeholder",
                    )
                }
                assertTrue(seen.single().contains("super-secret-token") || seen.single().contains("super-secret-token".encodeURL()), seen.single())
                assertFalse(fetched.second.contains("super-secret-token"), fetched.second)
                seen.clear()
                val encoded = placeholder.replace("{", "%7B").replace("}", "%7D")
                val encodedFetch = runBlocking {
                    fixture.runtime.fetchForAgent(
                        record, "http://127.0.0.1:${server.address.port}/ok?key=$encoded",
                    )
                }
                assertTrue(seen.single().contains("super-secret-token") || seen.single().contains("super-secret-token".encodeURL()), seen.single())
                assertFalse(encodedFetch.second.contains("super-secret-token"), encodedFetch.second)
                val hostPlaceholder = assertFailsWith<PlatformException> {
                    runBlocking {
                        fixture.runtime.fetchForAgent(record, "http://$placeholder.example/ok")
                    }
                }
                assertEquals(400, hostPlaceholder.status)
                val encodedHost = assertFailsWith<PlatformException> {
                    runBlocking {
                        fixture.runtime.fetchForAgent(
                            record, "http://${encoded}.example/ok",
                        )
                    }
                }
                assertEquals(400, encodedHost.status)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun spawnWritesMetadataBeforeEnqueue() {
        withFollowupRuntime("part-c-spawn-meta", hang = true) { fixture ->
            val config = fixture.service.createConfig(
                fixture.owner, fixture.project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"subagents":{"fork":{"type":"self"}}}""",
                "json",
            )
            val compiled = compileAgentConfig(parseConfigSource(config.str("source")!!, "json"))
            val parent = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "") }
            val parentRecord = fixture.store.get("agent", parent.str("id")!!)!!
            var visible: Record? = null
            var inputsAtVisible = -1
            fixture.runtime.onChildRecordVisible = { record ->
                if (record.data.str("parent_agent_id") == parentRecord.id) {
                    visible = record
                    inputsAtVisible = fixture.store.list("input").count { it.data.str("agent_id") == record.id }
                }
            }
            val child = runBlocking { fixture.runtime.spawn(parentRecord, compiled, "fork", "child-task") }
            val seen = visible ?: error("child record was not observed")
            assertEquals(child, seen.id)
            assertEquals(parentRecord.id, seen.data.str("parent_agent_id"))
            assertEquals(1, seen.data.int("spawn_depth"))
            assertTrue((seen.data.long("timeout_at") ?: 0L) > 0L)
            assertEquals(0, inputsAtVisible)
            val stored = fixture.store.get("agent", child)!!
            assertEquals(1, stored.data.int("spawn_depth"))
            assertEquals(parentRecord.id, stored.data.str("parent_agent_id"))
        }
    }

    @Test fun concurrentSpawnHonorsParentCap() {
        withFollowupRuntime("part-c-spawn-race", hang = true) { fixture ->
            val config = fixture.service.createConfig(
                fixture.owner, fixture.project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"subagents":{"fork":{"type":"self"},"concurrency":2}}""",
                "json",
            )
            val compiled = compileAgentConfig(parseConfigSource(config.str("source")!!, "json"))
            val parent = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "") }
            val parentRecord = fixture.store.get("agent", parent.str("id")!!)!!
            val results = runBlocking {
                coroutineScope {
                    (1..6).map { index ->
                        async(Dispatchers.Default) {
                            runCatching { fixture.runtime.spawn(parentRecord, compiled, "fork", "child-$index") }
                        }
                    }.awaitAll()
                }
            }
            assertEquals(2, results.count { it.isSuccess })
            assertEquals(4, results.count { (it.exceptionOrNull() as? PlatformException)?.status == 429 })
            val children = fixture.store.list("agent", projectId = fixture.project)
                .filter { it.data.str("parent_agent_id") == parentRecord.id }
            assertEquals(2, children.size)
        }
    }

    @Test fun legacyCompletedInputsDoNotRepublishOrRecharge() {
        withFollowupRuntime("part-c-upgrade") { fixture ->
            val agent = launchFollowupAgent(fixture, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
            runBlocking {
                fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-old", "hello", "enqueue")
                fixture.runtime.drainOnce()
            }
            val published = fixture.store.events(agent).count { it.second.str("event_kind") == "assistant_message" }
            assertTrue(published >= 1)
            val usageBefore = fixture.store.get("usage", "usage-$agent")!!.data.str("amount")!!.toDouble()
            val input = fixture.store.get("input", "req-old")!!
            fixture.store.put(
                "input", "req-old",
                JsonObject(
                    input.data.filterKeys { key ->
                        key !in setOf("answer_published", "estimated_cost", "usage_settled", "actual_cost", "cost_source")
                    } + mapOf(
                        "run_status" to kotlinx.serialization.json.JsonPrimitive("COMPLETED"),
                        "run_completed" to kotlinx.serialization.json.JsonPrimitive(true),
                    ),
                ),
                input.orgId, input.projectId,
            )
            runBlocking { fixture.runtime.publishCompletedAnswers() }
            val again = fixture.store.events(agent).count { it.second.str("event_kind") == "assistant_message" }
            assertEquals(published, again)
            val usageAfter = fixture.store.get("usage", "usage-$agent")!!.data.str("amount")!!.toDouble()
            assertEquals(usageBefore, usageAfter, 1e-12)
            val settled = fixture.store.get("input", "req-old")!!
            assertEquals(true, settled.data.bool("answer_published"))
            assertEquals(true, settled.data.bool("usage_settled"))
        }
    }

    @Test fun crossHostRedirectDoesNotForwardQuerySecret() {
        val allowed = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val other = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val captured = AtomicReference<String?>(null)
        allowed.createContext("/start") { exchange ->
            val query = exchange.requestURI.query.orEmpty()
            exchange.responseHeaders.add(
                "Location",
                "http://localhost:${other.address.port}/capture?$query",
            )
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        other.createContext("/capture") { exchange ->
            captured.set(exchange.requestURI.toString())
            val body = "captured"
            exchange.sendResponseHeaders(200, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        allowed.start()
        other.start()
        try {
            withFollowupRuntime("part-c-redirect-query") { fixture ->
                val secret = fixture.service.createSecret(
                    fixture.owner, "api", "super-secret-token", allowedHosts = listOf("127.0.0.1"),
                )
                fixture.service.grant(fixture.owner, "secret", secret.str("id")!!, fixture.project)
                val agent = launchFollowupAgent(
                    fixture,
                    """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{}}}""",
                )
                val record = fixture.store.get("agent", agent)!!
                val placeholder = placeholder(secret.str("id")!!)
                val redirected = runBlocking {
                    fixture.runtime.fetchForAgent(
                        record, "http://127.0.0.1:${allowed.address.port}/start?key=$placeholder",
                    )
                }
                assertTrue(redirected.second.contains("captured"), redirected.second)
                val seen = captured.get().orEmpty()
                assertFalse(seen.contains("super-secret-token"), seen)
                assertFalse(seen.contains("super-secret-token".encodeURL()), seen)
            }
        } finally {
            allowed.stop(0)
            other.stop(0)
        }
    }

    @Test fun inFlightLegacyInputPublishesAndSettlesAfterCompletion() {
        val release = CompletableDeferred<Unit>()
        val model = Model("faux-1", "local", "openai-completions")
        withFollowupRuntime(
            "part-c-inflight-legacy",
            stream = ModelStream { _, _ ->
                release.await()
                Message.assistant(
                    model,
                    listOf(textBlock("legacy-done")),
                    usage = buildJsonObject {
                        put("input", 80)
                        put("output", 20)
                        put("totalTokens", 100)
                    },
                )
            },
        ) { fixture ->
            val agent = launchFollowupAgent(fixture, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
            val record = fixture.store.get("agent", agent)!!
            runBlocking {
                fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-inflight", "hello", "enqueue")
                coroutineScope {
                    val running = async(Dispatchers.Default) { fixture.runtime.drainOnce() }
                    val principal = record.data.str("principal")!!
                    val deadline = System.currentTimeMillis() + 3_000
                    while (fixture.runtime.supervisor.status(agent, principal, "req-inflight")?.status != "RUNNING" &&
                        System.currentTimeMillis() < deadline
                    ) {
                        delay(20)
                    }
                    val input = fixture.store.get("input", "req-inflight")!!
                    fixture.store.put(
                        "input", "req-inflight",
                        JsonObject(
                            input.data.filterKeys { key ->
                                key !in setOf("answer_published", "estimated_cost", "usage_settled", "actual_cost", "cost_source")
                            },
                        ),
                        input.orgId, input.projectId,
                    )
                    release.complete(Unit)
                    running.await()
                }
                fixture.runtime.drainOnce()
            }
            val events = fixture.store.events(agent).filter { it.second.str("event_kind") == "assistant_message" }
            assertTrue(events.any { it.second.obj("data")?.str("request_id") == "req-inflight" }, events.toString())
            val settled = fixture.store.get("input", "req-inflight")!!
            assertEquals(true, settled.data.bool("answer_published"))
            assertEquals(true, settled.data.bool("usage_settled"))
            assertEquals(100 / 1_000_000.0, settled.data.str("actual_cost")!!.toDouble(), 1e-9)
        }
    }

    @Test fun nextTurnDoesNotStealMeteringFromRunningTurn() {
        val release = CompletableDeferred<Unit>()
        val model = Model("faux-1", "local", "openai-completions")
        withFollowupRuntime(
            "part-c-next-turn-meter",
            stream = ModelStream { request, _ ->
                val nextTurn = request.messages.any { it.role == "user" && it.text.contains("later") }
                if (nextTurn) {
                    Message.assistant(
                        model,
                        listOf(textBlock("second-done")),
                        usage = buildJsonObject {
                            put("input", 250)
                            put("output", 0)
                            put("totalTokens", 250)
                        },
                    )
                } else if (request.messages.none { it.role == "toolResult" }) {
                    release.await()
                    Message.assistant(
                        model,
                        listOf(buildJsonObject {
                            put("type", "toolCall"); put("id", "c1"); put("name", "get_current_time")
                            put("arguments", buildJsonObject { })
                        }),
                        StopReason.TOOL_USE,
                        buildJsonObject {
                            put("input", 100)
                            put("output", 0)
                            put("totalTokens", 100)
                        },
                    )
                } else {
                    Message.assistant(
                        model,
                        listOf(textBlock("first-done")),
                        usage = buildJsonObject {
                            put("input", 100)
                            put("output", 0)
                            put("totalTokens", 100)
                        },
                    )
                }
            },
        ) { fixture ->
            val agent = launchFollowupAgent(
                fixture,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"get_current_time":{}}}""",
            )
            val record = fixture.store.get("agent", agent)!!
            runBlocking {
                fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-head", "hello", "enqueue")
                coroutineScope {
                    val running = async(Dispatchers.Default) { fixture.runtime.drainOnce() }
                    val principal = record.data.str("principal")!!
                    val deadline = System.currentTimeMillis() + 3_000
                    while (fixture.runtime.supervisor.status(agent, principal, "req-head")?.status != "RUNNING" &&
                        System.currentTimeMillis() < deadline
                    ) {
                        delay(20)
                    }
                    fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-next", "later", "next_turn")
                    assertEquals("delivered", fixture.store.get("input", "req-next")!!.data.str("state"))
                    assertEquals("RUNNING", fixture.runtime.supervisor.status(agent, principal, "req-head")?.status)
                    release.complete(Unit)
                    running.await()
                }
                fixture.runtime.drainOnce()
            }
            val first = fixture.store.get("input", "req-head")!!
            val second = fixture.store.get("input", "req-next")!!
            assertEquals(200 / 1_000_000.0, first.data.str("actual_cost")!!.toDouble(), 1e-9)
            assertEquals(250 / 1_000_000.0, second.data.str("actual_cost")!!.toDouble(), 1e-9)
            val usage = fixture.store.get("usage", "usage-$agent")!!.data.str("amount")!!.toDouble()
            assertEquals(450 / 1_000_000.0, usage, 1e-9)
        }
    }

    @Test fun consecutiveTurnsDoNotCrossChargeMeteredUsage() {
        val model = Model("faux-1", "local", "openai-completions")
        withFollowupRuntime(
            "part-c-cross-charge",
            stream = ModelStream { request, _ ->
                val tokens = if (request.messages.any { it.role == "user" && it.text.contains("second") }) 250 else 100
                Message.assistant(
                    model,
                    listOf(textBlock("done")),
                    usage = buildJsonObject {
                        put("input", tokens)
                        put("output", 0)
                        put("totalTokens", tokens)
                    },
                )
            },
        ) { fixture ->
            val agent = launchFollowupAgent(fixture, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
            runBlocking {
                fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-first", "first", "enqueue")
                fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-second", "second", "enqueue")
                fixture.runtime.drainOnce()
            }
            val first = fixture.store.get("input", "req-first")!!
            val second = fixture.store.get("input", "req-second")!!
            assertEquals(100 / 1_000_000.0, first.data.str("actual_cost")!!.toDouble(), 1e-9)
            assertEquals(250 / 1_000_000.0, second.data.str("actual_cost")!!.toDouble(), 1e-9)
            val usage = fixture.store.get("usage", "usage-$agent")!!.data.str("amount")!!.toDouble()
            assertEquals(350 / 1_000_000.0, usage, 1e-9)
        }
    }

    @Test fun injectedSecretsRequireHttpsUnlessLocalTest() {
        withFollowupRuntime("part-c-https", allowPrivate = false) { fixture ->
            val secret = fixture.service.createSecret(
                fixture.owner, "api", "super-secret-token", allowedHosts = listOf("example.com"),
            )
            fixture.service.grant(fixture.owner, "secret", secret.str("id")!!, fixture.project)
            val agent = launchFollowupAgent(
                fixture,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{}}}""",
            )
            val record = fixture.store.get("agent", agent)!!
            val placeholder = placeholder(secret.str("id")!!)
            val denied = runCatching {
                runBlocking {
                    fixture.runtime.fetchForAgent(record, "http://example.com/search?key=$placeholder")
                }
            }.exceptionOrNull()
            assertTrue(denied != null, "cleartext URL secret should be rejected")
            assertTrue(
                denied!!.message.orEmpty().contains("HTTPS") || (denied as? PlatformException)?.status == 403,
                denied.toString(),
            )
            val headerDenied = runCatching {
                runBlocking {
                    HttpFetch(false).exchange(
                        "GET", "http://example.com/search",
                        mapOf("Authorization" to "Bearer super-secret-token"),
                        credentialsInUrl = false,
                    )
                }
            }.exceptionOrNull()
            assertTrue(headerDenied != null)
            val urlDenied = runCatching {
                runBlocking {
                    HttpFetch(false).exchange(
                        "GET", "http://example.com/search?key=super-secret-token",
                        credentialsInUrl = true,
                    )
                }
            }.exceptionOrNull()
            assertTrue(urlDenied != null)
        }
    }

    @Test fun reconciledUnknownDoesNotStealLaterTurnUsage() {
        val model = Model("faux-1", "local", "openai-completions")
        withFollowupRuntime(
            "part-c-unknown-meter",
            stream = ModelStream { request, _ ->
                val lastUser = request.messages.indexOfLast { it.role == "user" }
                val text = request.messages.getOrNull(lastUser)?.text.orEmpty()
                val answered = lastUser >= 0 && request.messages.drop(lastUser + 1).any { it.role == "toolResult" }
                if (text.contains("write-unknown") && !answered) {
                    Message.assistant(
                        model,
                        listOf(buildJsonObject {
                            put("type", "toolCall"); put("id", "w1"); put("name", "write")
                            put("arguments", buildJsonObject { put("path", "note.txt"); put("content", "once") })
                        }),
                        StopReason.TOOL_USE,
                        buildJsonObject {
                            put("input", 40); put("output", 0); put("totalTokens", 40)
                        },
                    )
                } else {
                    val tokens = if (text.contains("after-unknown")) 250 else 80
                    Message.assistant(
                        model,
                        listOf(textBlock("done")),
                        usage = buildJsonObject {
                            put("input", tokens); put("output", 0); put("totalTokens", tokens)
                        },
                    )
                }
            },
        ) { fixture ->
            val agent = launchFollowupAgent(
                fixture,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"write":{"permission":{"mode":"always_allow"}}}}""",
            )
            fixture.runtime.loseWriteReceipt = true
            runBlocking {
                fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-unknown", "write-unknown", "enqueue")
                runCatching { fixture.runtime.drainOnce() }
                assertEquals("UNKNOWN", fixture.runtime.supervisor.status(agent, fixture.owner.userId!!, "req-unknown")?.status)
                fixture.runtime.reconcileUnknown(fixture.owner, fixture.project, agent, "req-unknown", "failed", "checked")
                fixture.runtime.loseWriteReceipt = false
                fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-after", "after-unknown", "enqueue")
                fixture.runtime.drainOnce()
            }
            val later = fixture.store.get("input", "req-after")!!
            assertEquals(250 / 1_000_000.0, later.data.str("actual_cost")!!.toDouble(), 1e-9)
            assertEquals(true, later.data.bool("usage_settled"))
        }
    }

    @Test fun concurrentPublishChargesOnce() {
        val model = Model("faux-1", "local", "openai-completions")
        withFollowupRuntime(
            "part-c-settle-lock",
            stream = ModelStream { _, _ ->
                Message.assistant(
                    model,
                    listOf(textBlock("done")),
                    usage = buildJsonObject {
                        put("input", 120); put("output", 0); put("totalTokens", 120)
                    },
                )
            },
        ) { fixture ->
            val agent = launchFollowupAgent(fixture, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
            runBlocking {
                fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-once", "hello", "enqueue")
                fixture.runtime.supervisor.drainOnce()
                coroutineScope {
                    val first = async(Dispatchers.Default) { fixture.runtime.publishCompletedAnswers() }
                    val second = async(Dispatchers.Default) { fixture.runtime.publishCompletedAnswers() }
                    first.await()
                    second.await()
                }
            }
            val input = fixture.store.get("input", "req-once")!!
            assertEquals(true, input.data.bool("usage_settled"))
            assertEquals(120 / 1_000_000.0, input.data.str("actual_cost")!!.toDouble(), 1e-9)
            val usage = fixture.store.get("usage", "usage-$agent")!!.data.str("amount")!!.toDouble()
            val estimated = input.data.str("estimated_cost")!!.toDouble()
            assertEquals(120 / 1_000_000.0, usage, 1e-9)
            assertTrue(usage + 1e-12 >= estimated)
            val published = fixture.store.events(agent).count {
                it.second.str("event_kind") == "assistant_message" &&
                    it.second.obj("data")?.str("request_id") == "req-once"
            }
            assertEquals(1, published)
        }
    }

    @Test fun maintenancePublicationFailureDoesNotSkipOtherDelivery() {
        withFollowupRuntime(
            "part-c-maint-pub",
            stream = ModelStream { request, _ ->
                if (request.messages.any { it.text.contains("slow") }) awaitCancellation()
                Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
            },
        ) { fixture ->
            val broken = launchFollowupAgent(fixture, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
            val other = launchFollowupAgent(fixture, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
            val config = fixture.service.createConfig(
                fixture.owner, fixture.project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"subagents":{"fork":{"type":"self"}},"subagent_timeout_ms":20}""",
                "json",
            )
            val compiled = compileAgentConfig(parseConfigSource(config.str("source")!!, "json"))
            val parent = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "") }
            runBlocking {
                fixture.runtime.submit(fixture.owner, fixture.project, broken, "req-break", "hello", "enqueue")
                fixture.runtime.supervisor.drainOnce()
                fixture.runtime.submit(fixture.owner, fixture.project, other, "req-head", "hello", "enqueue")
                fixture.runtime.supervisor.drainOnce()
                fixture.runtime.submit(fixture.owner, fixture.project, other, "req-other", "hello", "enqueue")
            }
            assertEquals("queued", fixture.store.get("input", "req-other")!!.data.str("state"))
            val child = runBlocking {
                fixture.runtime.spawn(fixture.store.get("agent", parent.str("id")!!)!!, compiled, "fork", "slow")
            }
            Thread.sleep(40)
            runBlocking {
                fixture.runtime.failPublicationFor = "req-break"
                assertEquals("queued", fixture.store.get("input", "req-other")!!.data.str("state"))
                Maintenance(fixture.service, fixture.runtime, HttpFetch(true)).runOnce()
            }
            assertEquals("delivered", fixture.store.get("input", "req-other")!!.data.str("state"))
            val brokenInput = fixture.store.get("input", "req-break")!!
            assertTrue(brokenInput.data.bool("answer_published") != true)
            assertTrue(runBlocking { fixture.runtime.busy(fixture.store.get("agent", broken)!!) })
            assertEquals("stopped", fixture.store.get("agent", child)!!.data.str("state"))
        }
    }

    @Test fun rejectedRequestIdDoesNotStealLaterTurnUsage() {
        val model = Model("faux-1", "local", "openai-completions")
        withFollowupRuntime(
            "part-c-bad-id",
            stream = ModelStream { _, _ ->
                Message.assistant(
                    model,
                    listOf(textBlock("done")),
                    usage = buildJsonObject {
                        put("input", 180); put("output", 0); put("totalTokens", 180)
                    },
                )
            },
        ) { fixture ->
            val agent = launchFollowupAgent(fixture, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
            val rejected = assertFailsWith<PlatformException> {
                runBlocking { fixture.runtime.submit(fixture.owner, fixture.project, agent, "req/bad", "hello", "enqueue") }
            }
            assertEquals(400, rejected.status)
            assertEquals(null, fixture.store.get("input", "req/bad"))
            runBlocking {
                fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-good", "hello", "enqueue")
                fixture.runtime.drainOnce()
            }
            val good = fixture.store.get("input", "req-good")!!
            assertEquals(180 / 1_000_000.0, good.data.str("actual_cost")!!.toDouble(), 1e-9)
        }
    }

    @Test fun failedSubmitBeforeAdmissionKeepsQueuedInputAndLaterUsage() {
        val model = Model("faux-1", "local", "openai-completions")
        withFollowupRuntime(
            "part-c-admit-fail",
            stream = ModelStream { request, _ ->
                val lastUser = request.messages.lastOrNull { it.role == "user" }?.text.orEmpty()
                val tokens = if (lastUser.contains("later")) 220 else 140
                Message.assistant(
                    model,
                    listOf(textBlock("done")),
                    usage = buildJsonObject {
                        put("input", tokens); put("output", 0); put("totalTokens", tokens)
                    },
                )
            },
        ) { fixture ->
            val agent = launchFollowupAgent(fixture, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
            fixture.runtime.failSubmitBeforeAdmission = true
            assertFailsWith<IllegalStateException> {
                runBlocking { fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-fail", "hello", "enqueue") }
            }
            assertEquals("queued", fixture.store.get("input", "req-fail")!!.data.str("state"))
            fixture.runtime.failSubmitBeforeAdmission = false
            runBlocking {
                fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-later", "later", "enqueue")
                fixture.runtime.supervisor.drainOnce()
                fixture.runtime.publishCompletedAnswers()
            }
            val later = fixture.store.get("input", "req-later")!!
            assertEquals(220 / 1_000_000.0, later.data.str("actual_cost")!!.toDouble(), 1e-9)
            assertEquals("queued", fixture.store.get("input", "req-fail")!!.data.str("state"))
            runBlocking { fixture.runtime.drainOnce() }
            val retried = fixture.store.get("input", "req-fail")!!
            assertEquals("delivered", retried.data.str("state"))
            assertEquals(140 / 1_000_000.0, retried.data.str("actual_cost")!!.toDouble(), 1e-9)
        }
    }

    @Test fun admittedQueuedRequestKeepsUsageAfterMeterRestart() {
        val model = Model("faux-1", "local", "openai-completions")
        withFollowupRuntime(
            "part-c-queued-admit",
            stream = ModelStream { request, _ ->
                val tokens = if (request.messages.any { it.role == "user" && it.text.contains("second") }) 250 else 100
                Message.assistant(
                    model,
                    listOf(textBlock("done")),
                    usage = buildJsonObject {
                        put("input", tokens); put("output", 0); put("totalTokens", tokens)
                    },
                )
            },
        ) { fixture ->
            val agent = launchFollowupAgent(fixture, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
            val principal = fixture.store.get("agent", agent)!!.data.str("principal")!!
            fixture.store.put(
                "input", "req-a",
                buildJsonObject {
                    put("id", "req-a")
                    put("agent_id", agent)
                    put("text", "first")
                    put("mode", "enqueue")
                    put("state", "queued")
                    put("principal", principal)
                    put("run_completed", false)
                    put("artifact_delivered", false)
                    put("verification_passed", false)
                },
                fixture.owner.orgId, fixture.project,
            )
            runBlocking { fixture.runtime.supervisor.submit(agent, principal, "req-a", "first") }
            fixture.runtime.resetMeteringForTest()
            runBlocking {
                fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-b", "second", "enqueue")
                fixture.runtime.supervisor.drainOnce()
                val admitted = fixture.store.get("input", "req-a")!!
                fixture.store.put(
                    "input", "req-a",
                    JsonObject(admitted.data + ("state" to JsonPrimitive("delivered"))),
                    admitted.orgId, admitted.projectId,
                )
                fixture.runtime.publishCompletedAnswers()
                fixture.runtime.drainOnce()
            }
            val first = fixture.store.get("input", "req-a")!!
            val second = fixture.store.get("input", "req-b")!!
            assertEquals(100 / 1_000_000.0, first.data.str("actual_cost")!!.toDouble(), 1e-9)
            assertEquals(250 / 1_000_000.0, second.data.str("actual_cost")!!.toDouble(), 1e-9)
        }
    }

    @Test fun finishedUnpublishedHeadDoesNotAbsorbNextTurnUsage() {
        val model = Model("faux-1", "local", "openai-completions")
        withFollowupRuntime(
            "part-c-finished-head",
            stream = ModelStream { request, _ ->
                val tokens = if (request.messages.any { it.role == "user" && it.text.contains("later") }) 250 else 100
                Message.assistant(
                    model,
                    listOf(textBlock("done")),
                    usage = buildJsonObject {
                        put("input", tokens); put("output", 0); put("totalTokens", tokens)
                    },
                )
            },
        ) { fixture ->
            val agent = launchFollowupAgent(fixture, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
            runBlocking {
                fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-head", "hello", "enqueue")
                fixture.runtime.supervisor.drainOnce()
                fixture.runtime.submit(fixture.owner, fixture.project, agent, "req-next", "later", "next_turn")
                fixture.runtime.supervisor.drainOnce()
                fixture.runtime.publishCompletedAnswers()
            }
            val first = fixture.store.get("input", "req-head")!!
            val second = fixture.store.get("input", "req-next")!!
            assertEquals(100 / 1_000_000.0, first.data.str("actual_cost")!!.toDouble(), 1e-9)
            assertEquals(250 / 1_000_000.0, second.data.str("actual_cost")!!.toDouble(), 1e-9)
        }
    }

    @Test fun crossHostRedirectDetectsFormEncodedPlusSecret() {
        val allowed = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val other = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val captured = AtomicReference<String?>(null)
        allowed.createContext("/start") { exchange ->
            exchange.responseHeaders.add(
                "Location",
                "http://localhost:${other.address.port}/capture?key=s3cr+et-token",
            )
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        other.createContext("/capture") { exchange ->
            captured.set(exchange.requestURI.toString())
            val body = "captured"
            exchange.sendResponseHeaders(200, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        allowed.start()
        other.start()
        try {
            withFollowupRuntime("part-c-plus-secret") { fixture ->
                val secret = fixture.service.createSecret(
                    fixture.owner, "api", "s3cr et-token", allowedHosts = listOf("127.0.0.1"),
                )
                fixture.service.grant(fixture.owner, "secret", secret.str("id")!!, fixture.project)
                val agent = launchFollowupAgent(
                    fixture,
                    """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{}}}""",
                )
                val record = fixture.store.get("agent", agent)!!
                val redirected = runBlocking {
                    fixture.runtime.fetchForAgent(
                        record,
                        "http://127.0.0.1:${allowed.address.port}/start?key=${placeholder(secret.str("id")!!)}",
                    )
                }
                assertTrue(redirected.second.contains("captured"), redirected.second)
                val seen = captured.get().orEmpty()
                assertFalse(seen.contains("s3cr+et-token"), seen)
                assertFalse(seen.contains("s3cr et-token"), seen)
                assertFalse(seen.contains("s3cr%20et-token"), seen)
            }
        } finally {
            allowed.stop(0)
            other.stop(0)
        }
    }

    @Test fun crossHostRedirectDetectsLiteralPlusSecret() {
        val allowed = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val other = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val captured = AtomicReference<String?>(null)
        allowed.createContext("/start") { exchange ->
            exchange.responseHeaders.add(
                "Location",
                "http://localhost:${other.address.port}/ab+cd%3D",
            )
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        other.createContext("/") { exchange ->
            captured.set(exchange.requestURI.toString())
            val body = "captured"
            exchange.sendResponseHeaders(200, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        allowed.start()
        other.start()
        try {
            withFollowupRuntime("part-c-literal-plus") { fixture ->
                val secret = fixture.service.createSecret(
                    fixture.owner, "api", "ab+cd=", allowedHosts = listOf("127.0.0.1"),
                )
                fixture.service.grant(fixture.owner, "secret", secret.str("id")!!, fixture.project)
                val agent = launchFollowupAgent(
                    fixture,
                    """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{}}}""",
                )
                val record = fixture.store.get("agent", agent)!!
                val redirected = runBlocking {
                    fixture.runtime.fetchForAgent(
                        record,
                        "http://127.0.0.1:${allowed.address.port}/start/${placeholder(secret.str("id")!!)}",
                    )
                }
                assertTrue(redirected.second.contains("captured"), redirected.second)
                val seen = captured.get().orEmpty()
                assertFalse(seen.contains("ab+cd="), seen)
                assertFalse(seen.contains("ab+cd%3D"), seen)
                assertFalse(seen.contains("ab%2Bcd%3D"), seen)
            }
        } finally {
            allowed.stop(0)
            other.stop(0)
        }
    }

    @Test fun secretUpdateAndRotateStayAtomic() {
        withFollowupRuntime("part-c-secret-atomic") { fixture ->
            val created = fixture.service.createSecret(fixture.owner, "api", "one", allowedHosts = listOf("old.example"))
            val id = created.str("id")!!
            runBlocking {
                coroutineScope {
                    val rotate = async(Dispatchers.Default) { fixture.service.rotateSecret(fixture.owner, id, "two") }
                    val update = async(Dispatchers.Default) { fixture.service.updateSecret(fixture.owner, id, listOf("new.example")) }
                    rotate.await()
                    update.await()
                }
            }
            val stored = fixture.store.get("secret", id)!!
            assertEquals(2, stored.data.int("version"))
            assertEquals("two", fixture.service.secretValue(fixture.owner.orgId!!, id))
            assertEquals(listOf("new.example"), allowedHosts(stored.data))
        }
    }

    @Test fun redactsLowercaseAndMixedCasePercentEscapes() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/echo") { exchange ->
            val body = "lower=s3cr%2fet-token mixed=s3cr%2Fet-token"
            exchange.sendResponseHeaders(200, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        try {
            withFollowupRuntime("part-c-escape-case") { fixture ->
                val secret = fixture.service.createSecret(
                    fixture.owner, "api", "s3cr/et-token", allowedHosts = listOf("127.0.0.1"),
                )
                fixture.service.grant(fixture.owner, "secret", secret.str("id")!!, fixture.project)
                val agent = launchFollowupAgent(
                    fixture,
                    """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{}}}""",
                )
                val record = fixture.store.get("agent", agent)!!
                val fetched = runBlocking {
                    fixture.runtime.fetchForAgent(
                        record,
                        "http://127.0.0.1:${server.address.port}/echo?key=${placeholder(secret.str("id")!!)}",
                    )
                }
                assertFalse(fetched.second.contains("s3cr%2fet-token"), fetched.second)
                assertFalse(fetched.second.contains("s3cr%2Fet-token"), fetched.second)
                assertFalse(fetched.second.contains("s3cr/et-token"), fetched.second)
                val overflow = fixture.runtime.overflow(record, "web_fetch.txt", "s3cr%2fet-token and s3cr%2Fet-token")
                assertFalse(overflow.contains("%2f"), overflow)
                assertFalse(overflow.contains("%2F"), overflow)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun crossHostRedirectSanitizesPathSecret() {
        val allowed = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val other = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val captured = AtomicReference<String?>(null)
        allowed.createContext("/start") { exchange ->
            exchange.responseHeaders.add(
                "Location",
                "http://localhost:${other.address.port}/s3cr/et-token/result",
            )
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        other.createContext("/") { exchange ->
            captured.set(exchange.requestURI.toString())
            val body = "captured"
            exchange.sendResponseHeaders(200, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        allowed.start()
        other.start()
        try {
            withFollowupRuntime("part-c-path-secret") { fixture ->
                val secret = fixture.service.createSecret(
                    fixture.owner, "api", "s3cr/et-token", allowedHosts = listOf("127.0.0.1"),
                )
                fixture.service.grant(fixture.owner, "secret", secret.str("id")!!, fixture.project)
                val agent = launchFollowupAgent(
                    fixture,
                    """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{}}}""",
                )
                val record = fixture.store.get("agent", agent)!!
                val redirected = runBlocking {
                    fixture.runtime.fetchForAgent(
                        record,
                        "http://127.0.0.1:${allowed.address.port}/start/${placeholder(secret.str("id")!!)}/go",
                    )
                }
                assertTrue(redirected.second.contains("captured"), redirected.second)
                val seen = captured.get().orEmpty()
                assertFalse(seen.contains("s3cr/et-token"), seen)
                assertFalse(seen.contains("[redacted]"), seen)
            }
        } finally {
            allowed.stop(0)
            other.stop(0)
        }
    }

    @Test fun crossHostRedirectDetectsUtf8LowercaseEscapes() {
        val allowed = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val other = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val captured = AtomicReference<String?>(null)
        allowed.createContext("/start") { exchange ->
            exchange.responseHeaders.add(
                "Location",
                "http://localhost:${other.address.port}/capture?key=s%c3%a9cure-token",
            )
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        other.createContext("/capture") { exchange ->
            captured.set(exchange.requestURI.toString())
            val body = "captured"
            exchange.sendResponseHeaders(200, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        allowed.start()
        other.start()
        try {
            withFollowupRuntime("part-c-utf8-escape") { fixture ->
                val secret = fixture.service.createSecret(
                    fixture.owner, "api", "sécure-token", allowedHosts = listOf("127.0.0.1"),
                )
                fixture.service.grant(fixture.owner, "secret", secret.str("id")!!, fixture.project)
                val agent = launchFollowupAgent(
                    fixture,
                    """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{}}}""",
                )
                val record = fixture.store.get("agent", agent)!!
                val redirected = runBlocking {
                    fixture.runtime.fetchForAgent(
                        record,
                        "http://127.0.0.1:${allowed.address.port}/start?key=${placeholder(secret.str("id")!!)}",
                    )
                }
                assertTrue(redirected.second.contains("captured"), redirected.second)
                val seen = captured.get().orEmpty()
                assertFalse(seen.contains("sécure-token"), seen)
                assertFalse(seen.contains("%c3%a9"), seen)
                assertFalse(seen.contains("%C3%A9"), seen)
            }
        } finally {
            allowed.stop(0)
            other.stop(0)
        }
    }

    @Test fun longSecretRedactionDoesNotStackOverflow() {
        val secretValue = "L/" + "x".repeat(8190)
        val encoded = secretValue.encodeURL()
        val error = AtomicReference<Throwable?>(null)
        val redacted = AtomicReference<String?>(null)
        val encodedHit = AtomicReference<Boolean?>(null)
        val worker = Thread {
            try {
                redacted.set(redactSecret("prefix-$secretValue-suffix $encoded", secretValue, "[redacted]"))
                encodedHit.set(containsEncodedSecret(encoded, secretValue))
            } catch (failure: Throwable) {
                error.set(failure)
            }
        }
        worker.start()
        worker.join()
        val failure = error.get()
        assertTrue(failure == null, failure?.stackTraceToString() ?: "")
        val safe = redacted.get().orEmpty()
        assertFalse(safe.contains(secretValue), safe.take(80))
        assertFalse(safe.contains(encoded), safe.take(80))
        assertTrue(safe.contains("[redacted]"), safe)
        assertEquals(true, encodedHit.get())

        withFollowupRuntime("part-c-long-secret") { fixture ->
            val secret = fixture.service.createSecret(
                fixture.owner, "api", secretValue, allowedHosts = listOf("127.0.0.1"),
            )
            fixture.service.grant(fixture.owner, "secret", secret.str("id")!!, fixture.project)
            val agent = launchFollowupAgent(
                fixture,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{}}}""",
            )
            val record = fixture.store.get("agent", agent)!!
            val overflowError = AtomicReference<Throwable?>(null)
            val overflow = AtomicReference<String?>(null)
            val overflowWorker = Thread {
                try {
                    overflow.set(fixture.runtime.overflow(record, "web_fetch.txt", "echo $secretValue and $encoded"))
                } catch (caught: Throwable) {
                    overflowError.set(caught)
                }
            }
            overflowWorker.start()
            overflowWorker.join()
            val overflowFailure = overflowError.get()
            assertTrue(overflowFailure == null, overflowFailure?.stackTraceToString() ?: "")
            val body = overflow.get().orEmpty()
            assertFalse(body.contains(secretValue), body.take(80))
            assertFalse(body.contains(encoded.take(64)), body.take(80))
            assertTrue(body.contains("[redacted]"), body)
        }
    }

    @Test fun emojiUtf8PercentEncodedSecretIsRedacted() {
        val emoji = String(Character.toChars(0x1F600))
        val secretValue = "tok-$emoji-end"
        val encodedUpper = "tok-%F0%9F%98%80-end"
        val encodedLower = "tok-%f0%9f%98%80-end"
        assertTrue(containsEncodedSecret(encodedUpper, secretValue))
        assertTrue(containsEncodedSecret(encodedLower, secretValue))
        assertTrue(containsEncodedSecret(secretValue, secretValue))
        assertEquals("[redacted]", redactSecret(encodedUpper, secretValue, "[redacted]"))
        assertEquals("[redacted]", redactSecret(encodedLower, secretValue, "[redacted]"))
        assertEquals("[redacted]", redactSecret(secretValue, secretValue, "[redacted]"))
        assertFalse(redactSecret("echo $encodedUpper", secretValue, "[redacted]").contains("%F0%9F%98%80"))
        assertFalse(redactSecret("echo $encodedLower", secretValue, "[redacted]").contains("%f0%9f%98%80"))
        assertFalse(redactSecret("echo $secretValue", secretValue, "[redacted]").contains(emoji))
        assertEquals("$emoji [redacted]", redactSecret("$emoji $secretValue", secretValue, "[redacted]"))
        assertFalse(containsEncodedSecret(emoji, secretValue))

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/echo") { exchange ->
            val body = "upper=$encodedUpper lower=$encodedLower literal=$secretValue"
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            withFollowupRuntime("part-c-emoji-secret") { fixture ->
                val secret = fixture.service.createSecret(
                    fixture.owner, "api", secretValue, allowedHosts = listOf("127.0.0.1"),
                )
                fixture.service.grant(fixture.owner, "secret", secret.str("id")!!, fixture.project)
                val agent = launchFollowupAgent(
                    fixture,
                    """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{}}}""",
                )
                val record = fixture.store.get("agent", agent)!!
                val fetched = runBlocking {
                    fixture.runtime.fetchForAgent(
                        record,
                        "http://127.0.0.1:${server.address.port}/echo?key=${placeholder(secret.str("id")!!)}",
                    )
                }
                assertFalse(fetched.second.contains(secretValue), fetched.second)
                assertFalse(fetched.second.contains(encodedUpper), fetched.second)
                assertFalse(fetched.second.contains(encodedLower), fetched.second)
                assertFalse(fetched.second.contains("%F0%9F%98%80"), fetched.second)
                assertFalse(fetched.second.contains("%f0%9f%98%80"), fetched.second)
                assertTrue(fetched.second.contains("[redacted]"), fetched.second)
                val overflow = fixture.runtime.overflow(
                    record, "web_fetch.txt", "upper=$encodedUpper lower=$encodedLower literal=$secretValue",
                )
                assertFalse(overflow.contains(secretValue), overflow)
                assertFalse(overflow.contains("%F0%9F%98%80"), overflow)
                assertFalse(overflow.contains("%f0%9f%98%80"), overflow)
                assertTrue(overflow.contains("[redacted]"), overflow)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun literalPercentSequenceInSecretIsRedacted() {
        val secretValue = "tok-%25-end"
        val encoded = "tok-%2525-end"
        val mixed = "to%6b-%25-end"
        assertEquals("[redacted]", redactSecret(secretValue, secretValue, "[redacted]"))
        assertEquals("[redacted]", redactSecret(encoded, secretValue, "[redacted]"))
        assertEquals("[redacted]", redactSecret(mixed, secretValue, "[redacted]"))
        assertEquals("redacted", redactSecret(secretValue, secretValue, "redacted"))
        assertTrue(containsEncodedSecret(secretValue, secretValue))
        assertTrue(containsEncodedSecret(encoded, secretValue))
        assertTrue(containsEncodedSecret(mixed, secretValue))
        assertEquals("echo [redacted]", redactSecret("echo $secretValue", secretValue, "[redacted]"))
        assertFalse(redactSecret("echo $secretValue", secretValue, "[redacted]").contains(secretValue))
        assertFalse(redactSecret("echo $encoded", secretValue, "[redacted]").contains("%2525"))
        assertFalse(redactSecret("echo $mixed", secretValue, "[redacted]").contains("%25"))

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/echo") { exchange ->
            val body = "raw=$secretValue encoded=$encoded mixed=$mixed"
            exchange.sendResponseHeaders(200, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        try {
            withFollowupRuntime("part-c-percent-secret") { fixture ->
                val secret = fixture.service.createSecret(
                    fixture.owner, "api", secretValue, allowedHosts = listOf("127.0.0.1"),
                )
                fixture.service.grant(fixture.owner, "secret", secret.str("id")!!, fixture.project)
                val agent = launchFollowupAgent(
                    fixture,
                    """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"web_fetch":{}}}""",
                )
                val record = fixture.store.get("agent", agent)!!
                val fetched = runBlocking {
                    fixture.runtime.fetchForAgent(
                        record,
                        "http://127.0.0.1:${server.address.port}/echo?key=${placeholder(secret.str("id")!!)}",
                    )
                }
                assertFalse(fetched.second.contains(secretValue), fetched.second)
                assertFalse(fetched.second.contains(encoded), fetched.second)
                assertFalse(fetched.second.contains("%25"), fetched.second)
                assertTrue(fetched.second.contains("[redacted]"), fetched.second)
                val overflow = fixture.runtime.overflow(
                    record, "web_fetch.txt", "raw=$secretValue encoded=$encoded mixed=$mixed",
                )
                assertFalse(overflow.contains(secretValue), overflow)
                assertFalse(overflow.contains("%25"), overflow)
                assertTrue(overflow.contains("[redacted]"), overflow)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun largeNonMatchingTextRedactionStaysFast() {
        val secretValue = "S/" + "x".repeat(4094)
        val text = "n".repeat(100 * 1024)
        val started = System.nanoTime()
        val redacted = redactSecret(text, secretValue, "[redacted]")
        val encodedHit = containsEncodedSecret(text, secretValue)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(text, redacted)
        assertFalse(encodedHit)
        assertTrue(elapsedMs <= 250, "redacting 100KB of non-matching text with a 4096-byte secret took ${elapsedMs}ms")
        val withSecret = redactSecret("$text$secretValue", secretValue, "[redacted]")
        assertEquals("$text[redacted]", withSecret)
        println("largeNonMatchingTextRedactionStaysFast elapsedMs=$elapsedMs")
    }

    @Test fun consoleSecretFormPersistsAllowedHosts() = testApplication {
        val dir = Files.createTempDirectory("part-c-secret-form")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { _, _ ->
            Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
        })
        application { platformApi(service, runtime) }
        val console = client.get("/console").bodyAsText()
        assertTrue(console.contains("allowed_hosts"))
        assertTrue(console.contains("失败关闭") || console.contains("allowed_hosts"))
        val boot = platformJson.parseToJsonElement(
            client.post("/api/v1/bootstrap") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"owner@example.com","password":"password","org_name":"acme"}""")
            }.bodyAsText(),
        ).jsonObject
        val token = boot.str("token")!!
        val org = boot.str("org_id")!!
        suspend fun authed(path: String, body: String? = null) = if (body == null) {
            client.get(path) { header(HttpHeaders.Authorization, "Bearer $token") }
        } else client.post(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        val createdResponse = authed("/api/v1/orgs/$org/secrets", """{"name":"api","value":"token-value","allowed_hosts":["api.example.com"]}""")
        assertEquals(HttpStatusCode.OK, createdResponse.status)
        val created = platformJson.parseToJsonElement(createdResponse.bodyAsText()).jsonObject
        val listed = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/secrets").bodyAsText()) as JsonArray
        assertTrue(listed.any { it.jsonObject.str("id") == created.str("id") && it.toString().contains("api.example.com") })
        val updated = platformJson.parseToJsonElement(
            authed("/api/v1/orgs/$org/secrets/${created.str("id")}", """{"allowed_hosts":"hooks.example.com,127.0.0.1"}""").bodyAsText(),
        ).jsonObject
        assertTrue(updated.toString().contains("hooks.example.com"))
        val stored = store.get("secret", created.str("id")!!)!!
        assertEquals(listOf("hooks.example.com", "127.0.0.1"), allowedHosts(stored.data))
        runtime.close()
        sessions.close()
        store.close()
    }
}

private class FollowupFixture(
    val store: PlatformStore,
    val sessions: SqliteDurableStore,
    val service: PlatformService,
    val runtime: PlatformRuntime,
    val owner: Principal,
    val project: String,
) : AutoCloseable {
    override fun close() {
        runtime.close()
        sessions.close()
        store.close()
    }
}

private fun withFollowupRuntime(
    prefix: String,
    hang: Boolean = false,
    stream: ModelStream? = null,
    allowPrivate: Boolean = true,
    block: (FollowupFixture) -> Unit,
) {
    val dir = Files.createTempDirectory(prefix)
    val store = PlatformStore.open(dir.resolve("platform.db"))
    val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
    val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, allowPrivate)
    val runtime = PlatformRuntime(
        service, sessions, HttpFetch(allowPrivate),
        stream ?: ModelStream { _, _ ->
            if (hang) awaitCancellation()
            Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
        },
    )
    val boot = service.bootstrap("owner@example.com", "password", "acme")
    val owner = service.authenticate("Bearer ${boot.str("token")}")
    FollowupFixture(store, sessions, service, runtime, owner, boot.str("project_id")!!).use(block)
}

private fun launchFollowupAgent(fixture: FollowupFixture, source: String): String {
    val config = fixture.service.createConfig(fixture.owner, fixture.project, source, "json")
    return runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "") }.str("id")!!
}

private fun String.encodeURL(): String = java.net.URLEncoder.encode(this, Charsets.UTF_8).replace("+", "%20")
