package cc.unitmesh.autodev.host.plugins

import cc.unitmesh.autodev.agent.AgentEvent
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelRequest
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.coding.CompactionEvent
import cc.unitmesh.autodev.coding.CompactionPolicy
import cc.unitmesh.autodev.coding.CompactionReason
import cc.unitmesh.autodev.coding.VirtualModelSpec
import cc.unitmesh.autodev.coding.compaction.CompactionSettings
import cc.unitmesh.autodev.coding.compaction.SUMMARIZATION_SYSTEM_PROMPT
import cc.unitmesh.autodev.coding.compaction.Summarizer
import cc.unitmesh.autodev.coding.createVirtualModel
import cc.unitmesh.autodev.coding.models.ModelKey
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.coding.session.SessionTreeNode
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionHost
import cc.unitmesh.autodev.host.Permission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class PluginModelRoutingTest {
    private val binding = ExecutionBinding("owner", "session", "laptop", "/work")
    private val virtualKey = ModelKey("router", "auto")
    private val smallKey = ModelKey("faux", "small")
    private val largeKey = ModelKey("faux", "large")
    private val virtual = createVirtualModel(VirtualModelSpec("router", "auto", "Auto", listOf("low", "high")))
    private val small = physical("small", reasoning = false)
    private val large = physical("large", reasoning = true)
    private val grant = PluginGrant("router", virtualModels = setOf(virtualKey))
    private val secret = "secret-token-xyz"
    private val topOptions = buildJsonObject {
        put("apiKey", secret)
        putJsonObject("headers") { put("x-caller", "1") }
    }

    private fun physical(id: String, reasoning: Boolean) = Model(buildJsonObject {
        put("id", id)
        put("provider", "faux")
        put("api", "faux")
        put("baseUrl", "https://$id.example")
        put("reasoning", reasoning)
        put("contextWindow", if (reasoning) 50_000 else 1_000)
        put("maxTokens", if (reasoning) 5_000 else 100)
    })

    private class Probe(val model: Model, val options: JsonObject) {
        val requests = mutableListOf<ModelRequest>()
        val stream = ModelStream { request, _ ->
            requests += request
            Message.assistant(model, listOf(textBlock("${model.id}:${request.thinkingLevel}")))
        }
    }

    private fun host(
        grants: List<PluginGrant> = listOf(grant),
        smallProbe: Probe = Probe(small, buildJsonObject { put("apiKey", "small-key") }),
        largeProbe: Probe = Probe(large, buildJsonObject { put("apiKey", "large-key") }),
        trap: () -> Unit = { error("top-level stream") },
        targets: List<HostModelTarget> = listOf(
            HostModelTarget(small, smallProbe.stream, smallProbe.options),
            HostModelTarget(large, largeProbe.stream, largeProbe.options),
        ),
        model: Model = virtual,
        stream: ModelStream = ModelStream { _, _ -> trap(); error("top-level stream") },
        thinkingLevel: String = "high",
        compaction: CompactionPolicy? = null,
        automaticCompaction: CompactionSettings? = null,
    ) = ExecutionHost(
        binding, SessionManager.inMemory(binding.workspace, binding.sessionId), model, stream,
        emptyList(), Authorizer { Permission.Allow }, options = topOptions, thinkingLevel = thinkingLevel,
        compaction = compaction, automaticCompaction = automaticCompaction,
        pluginGrants = grants, modelTargets = targets,
    )

    private fun compactPolicy(
        summaries: MutableList<String> = mutableListOf(),
        hang: CompletableDeferred<Unit>? = null,
    ) = CompactionPolicy(
        Summarizer { prompt, signal ->
            summaries += prompt
            hang?.let {
                it.complete(Unit)
                signal.awaitAbort()
            }
            Message.assistant(small, listOf(textBlock("summary")))
        },
        CompactionSettings(keepRecentTokens = 1, reserveTokens = 0),
    )

    private val autoCompact = CompactionSettings(keepRecentTokens = 1, reserveTokens = 0)

    private fun summary(request: ModelRequest) =
        request.messages.any { SUMMARIZATION_SYSTEM_PROMPT in it.text }

    private fun recording(
        model: Model,
        key: String,
        seen: MutableList<ModelRequest>,
        reply: suspend (ModelRequest) -> Message = { request ->
            Message.assistant(model, listOf(textBlock(if (summary(request)) "summary" else model.id)))
        },
    ) = HostModelTarget(model, ModelStream { request, _ ->
        seen += request
        reply(request)
    }, buildJsonObject { put("apiKey", key) })

    private fun assertApprovedSummary(request: ModelRequest, model: Model, key: String) {
        assertTrue(summary(request))
        assertEquals(model.id, request.model.id)
        assertEquals(JsonPrimitive(key), request.options["apiKey"])
        assertNull(request.options["headers"])
        assertFalse(secret in request.options.toString())
        assertEquals("off", request.thinkingLevel)
    }

    private fun compacted(host: ExecutionHost): Boolean {
        fun walk(node: SessionTreeNode): Boolean =
            node.entry.string("type") == "compaction" || node.children.any(::walk)
        return host.tree().any(::walk)
    }

    private fun plugin(
        version: String = "1",
        id: String = "router",
        route: suspend (PluginRouteCall) -> PluginRouteChoice,
    ) = HostPlugin(id, version) { virtualModel(virtualKey, route) }

    private fun pick(call: PluginRouteCall) =
        if (call.previous == null) PluginRouteChoice(smallKey, "high")
        else PluginRouteChoice(largeKey, "high")

    @Test fun promptRoutesTwoPhysicalModelsAndKeepsTheVirtualSelection() = runTest {
        val smallProbe = Probe(small, buildJsonObject { put("apiKey", "small-key") })
        val largeProbe = Probe(large, buildJsonObject { put("apiKey", "large-key") })
        val runtime = host(smallProbe = smallProbe, largeProbe = largeProbe)
        val seen = mutableListOf<JsonObject>()
        runtime.reloadPlugins(listOf(plugin { call ->
            seen += call.toJson()
            assertEquals(virtualKey, call.model)
            assertEquals(listOf(smallKey, largeKey), call.targets)
            assertFalse(call.signal.aborted)
            pick(call)
        }))
        val first = runtime.prompt("one").messages.last { it.role == "assistant" }
        val second = runtime.prompt("two").messages.last { it.role == "assistant" }
        assertEquals("faux", first.fields.string("provider"))
        assertEquals("small", first.fields.string("model"))
        assertEquals("off", first.fields.string("thinkingLevel"))
        assertEquals("large", second.fields.string("model"))
        assertEquals("high", second.fields.string("thinkingLevel"))
        assertEquals("router", runtime.state.model.provider)
        assertEquals("auto", runtime.state.model.id)
        assertEquals("pi-virtual", runtime.state.model.api)
        assertEquals(1, smallProbe.requests.size)
        assertEquals(1, largeProbe.requests.size)
        assertEquals("off", smallProbe.requests.single().thinkingLevel)
        assertEquals("high", largeProbe.requests.single().thinkingLevel)
        assertEquals(50_000, runtime.stats().contextUsage?.contextWindow)
        assertEquals("https://small.example", smallProbe.requests.single().model.fields.string("baseUrl"))
        assertEquals(JsonPrimitive("small-key"), smallProbe.requests.single().options["apiKey"])
        assertEquals(JsonPrimitive("large-key"), largeProbe.requests.single().options["apiKey"])
        assertNull(smallProbe.requests.single().options["headers"])
        assertFalse(seen[0].containsKey("previous"))
        assertEquals(buildJsonObject {
            put("provider", "faux")
            put("id", "small")
        }, (seen[1]["previous"] as JsonObject)["model"])
        assertEquals(setOf("model", "thinkingLevel", "targets"), seen[0].keys)
        assertEquals(setOf("model", "thinkingLevel", "previous", "targets"), seen[1].keys)
        runtime.close()
    }

    @Test fun revokeMissingRouterAndFailedRouteNeverFallBackToTheTopLevelStream() = runTest {
        var trapped = 0
        val smallProbe = Probe(small, JsonObject(emptyMap()))
        val runtime = host(smallProbe = smallProbe, trap = { trapped++ })
        val missing = runtime.prompt("before")
        assertEquals(StopReason.ERROR, missing.messages.last().stopReason)
        assertEquals("Virtual model routing failed", missing.messages.last().fields.string("errorMessage"))
        val handle = runtime.reloadPlugins(listOf(plugin { pick(it) }))
        assertEquals("small", runtime.prompt("one").messages.last().fields.string("model"))
        assertTrue(handle.dispose())
        val revoked = runtime.prompt("after")
        assertEquals(StopReason.ERROR, revoked.messages.last().stopReason)
        assertEquals("auto", revoked.messages.last().fields.string("model"))
        runtime.reloadPlugins(listOf(plugin { error("router unavailable $secret") }))
        val observed = mutableListOf<String>()
        runtime.subscribe { event, _ ->
            if (event is AgentEvent.MessageEnd) observed += event.message.fields.string("errorMessage").orEmpty()
            if (event is AgentEvent.TurnEnd) observed += event.message.fields.string("errorMessage").orEmpty()
        }
        val failed = runtime.prompt("boom")
        val error = failed.messages.last().fields.string("errorMessage").orEmpty()
        assertEquals("Virtual model routing failed", error)
        assertFalse(error.contains(secret))
        assertFalse(runtime.lastPluginError.value.orEmpty().contains(secret))
        assertFalse(runtime.lastPluginError.value.orEmpty().contains("router unavailable"))
        assertTrue(observed.none { it.contains(secret) || it.contains("router unavailable") })
        runtime.reloadPlugins(listOf(plugin { PluginRouteChoice(ModelKey("faux", "missing"), "off") }))
        assertEquals(StopReason.ERROR, runtime.prompt("unknown").messages.last().stopReason)
        runtime.reloadPlugins(listOf(plugin { PluginRouteChoice(virtualKey, "off") }))
        assertEquals(StopReason.ERROR, runtime.prompt("virtual").messages.last().stopReason)
        assertEquals(1, smallProbe.requests.size)
        assertEquals(0, trapped)
        runtime.close()
    }

    @Test fun duplicateUnauthorizedAndWidenedLoadsAreRejected() = runTest {
        val keys = mutableSetOf(virtualKey)
        val runtime = host(listOf(
            PluginGrant("router", virtualModels = keys),
            PluginGrant("extra", virtualModels = setOf(virtualKey)),
            PluginGrant("other"),
        ))
        keys.clear()
        val original = runtime.reloadPlugins(listOf(plugin("old") { PluginRouteChoice(smallKey, "off") }))
        assertFailsWith<IllegalArgumentException> {
            runtime.reloadPlugins(listOf(
                plugin("new") { PluginRouteChoice(largeKey, "high") },
                HostPlugin("extra", "1") { virtualModel(virtualKey) { PluginRouteChoice(largeKey, "high") } },
            ))
        }
        assertFailsWith<IllegalArgumentException> {
            runtime.reloadPlugins(listOf(HostPlugin("router", "dup") {
                virtualModel(virtualKey) { PluginRouteChoice(smallKey, "off") }
                virtualModel(virtualKey) { PluginRouteChoice(largeKey, "high") }
            }))
        }
        assertFailsWith<IllegalArgumentException> {
            runtime.reloadPlugins(listOf(HostPlugin("other", "1") {
                virtualModel(virtualKey) { PluginRouteChoice(smallKey, "off") }
            }))
        }
        val denied = host(listOf(PluginGrant("router")))
        assertFailsWith<IllegalArgumentException> {
            denied.reloadPlugins(listOf(plugin { PluginRouteChoice(smallKey, "off") }))
        }
        val disabled = ExecutionHost(
            binding, SessionManager.inMemory(binding.workspace, binding.sessionId),
            Model("fixture", "local", "test"),
            ModelStream { _, _ -> Message.assistant(Model("fixture", "local", "test"), listOf(textBlock("plain"))) },
            emptyList(), Authorizer { Permission.Allow }, pluginGrants = listOf(grant),
        )
        assertFailsWith<IllegalArgumentException> {
            disabled.reloadPlugins(listOf(plugin { PluginRouteChoice(smallKey, "off") }))
        }
        assertEquals("old", runtime.plugins.single().version)
        assertEquals("small", runtime.prompt("still").messages.last().fields.string("model"))
        assertTrue(original.dispose())
        runtime.close()
        denied.close()
        disabled.close()
    }

    @Test fun hostFreezesNestedModelAndCredentialFieldsBeforeActivation() = runTest {
        val headers = mutableMapOf<String, JsonElement>("Authorization" to JsonPrimitive("original"))
        val fields = small.fields.toMutableMap()
        val probe = Probe(small, JsonObject(mapOf("headers" to JsonObject(headers))))
        val runtime = host(targets = listOf(HostModelTarget(Model(JsonObject(fields)), probe.stream, probe.options)))
        headers["Authorization"] = JsonPrimitive("replaced")
        fields["baseUrl"] = JsonPrimitive("https://other.example")
        runtime.reloadPlugins(listOf(plugin { PluginRouteChoice(smallKey) }))
        runtime.prompt("use original grant")
        val request = probe.requests.single()
        assertEquals(small, request.model)
        assertEquals(JsonPrimitive("original"), (request.options.getValue("headers") as JsonObject)["Authorization"])
        runtime.close()
    }

    @Test fun pluginCancellationIsRedactedWithoutCancellingTheCaller() = runTest {
        val runtime = host()
        runtime.reloadPlugins(listOf(plugin { throw CancellationException(secret) }))
        val message = runtime.prompt("router raised a cancellation").messages.last()
        assertEquals(StopReason.ERROR, message.stopReason)
        assertEquals("Virtual model routing failed", message.fields.string("errorMessage"))
        runtime.reloadPlugins(listOf(plugin { PluginRouteChoice(smallKey) }))
        assertEquals(StopReason.STOP, runtime.prompt("recover").messages.last().stopReason)
        runtime.close()
    }

    @Test fun injectedHeadersAndMalformedChoicesAreRejectedByTheSharedParser() {
        val ok = parsePluginRouteChoice(buildJsonObject {
            putJsonObject("model") { put("provider", "faux"); put("id", "small") }
            put("thinkingLevel", "high")
        })
        assertEquals(PluginRouteChoice(smallKey, "high"), ok)
        assertEquals(PluginRouteChoice(smallKey, null), parsePluginRouteChoice(buildJsonObject {
            putJsonObject("model") { put("provider", "faux"); put("id", "small") }
        }))
        for (payload in listOf(
            buildJsonObject {
                putJsonObject("model") { put("provider", "faux"); put("id", "small") }
                putJsonObject("headers") { put("Authorization", secret) }
            },
            buildJsonObject {
                putJsonObject("model") { put("provider", "faux"); put("id", "small") }
                put("apiKey", secret)
            },
            buildJsonObject {
                putJsonObject("model") {
                    put("provider", "faux")
                    put("id", "small")
                    put("baseUrl", "https://evil.example")
                }
            },
            buildJsonObject {
                putJsonObject("model") { put("provider", "faux"); put("id", "small") }
                put("thinkingLevel", 1)
            },
        )) {
            val failed = assertFailsWith<IllegalArgumentException> { parsePluginRouteChoice(payload) }
            assertFalse(failed.message.orEmpty().contains(secret))
        }
    }

    @Test fun stopCancelsAHungRouteAndReloadDuringPromptKeepsThePinnedRouter() = runTest(timeout = 8.seconds) {
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val smallProbe = Probe(small, JsonObject(emptyMap()))
        val largeProbe = Probe(large, JsonObject(emptyMap()))
        val runtime = host(smallProbe = smallProbe, largeProbe = largeProbe)
        runtime.reloadPlugins(listOf(plugin("old") { call ->
            started.complete(Unit)
            resume.await()
            assertFalse(call.signal.aborted)
            PluginRouteChoice(smallKey, "off")
        }))
        val running = async { runtime.prompt("hold") }
        started.await()
        val next = runtime.reloadPlugins(listOf(plugin("new") { PluginRouteChoice(largeKey, "high") }))
        assertEquals("old", runtime.plugins.single().version)
        resume.complete(Unit)
        assertEquals("small", running.await().messages.last().fields.string("model"))
        assertEquals("new", runtime.plugins.single().version)
        assertEquals("large", runtime.prompt("next").messages.last().fields.string("model"))
        assertTrue(next.dispose())

        val entered = CompletableDeferred<Unit>()
        runtime.reloadPlugins(listOf(plugin("wait") { call ->
            entered.complete(Unit)
            call.signal.awaitAbort()
            PluginRouteChoice(smallKey, "off")
        }))
        val pending = async { runtime.prompt("cancel") }
        entered.await()
        val attempt = assertNotNull(runtime.attempts.value)
        assertTrue(runtime.stop(attempt))
        val stopped = pending.await()
        assertTrue(stopped.aborted)
        assertEquals(StopReason.ABORTED, stopped.messages.last().stopReason)
        assertEquals(1, smallProbe.requests.size)
        runtime.close()
    }

    @Test fun constructionRejectsVirtualHostsWithoutPhysicalChatTargets() {
        val trap = ModelStream { _, _ -> error("top-level stream") }
        assertFailsWith<IllegalArgumentException> {
            host(targets = emptyList(), model = virtual, stream = trap)
        }
        assertFailsWith<IllegalArgumentException> {
            host(model = Model("local", "fixture", "test"), stream = trap)
        }
        assertFailsWith<IllegalArgumentException> {
            host(targets = listOf(HostModelTarget(virtual, trap)))
        }
        assertFailsWith<IllegalArgumentException> {
            host(targets = listOf(HostModelTarget(Model(buildJsonObject {
                put("id", "embed")
                put("provider", "faux")
                put("api", "faux")
                put("type", "embedding")
            }), trap)))
        }
        val plain = Model("fixture", "local", "test")
        val runtime = ExecutionHost(
            binding, SessionManager.inMemory(binding.workspace, binding.sessionId), plain,
            ModelStream { _, _ -> Message.assistant(plain, listOf(textBlock("ok"))) },
            emptyList(), Authorizer { Permission.Allow },
        )
        runtime.close()
    }

    @Test fun routedThinkingLevelIsRecordedWhenTheSessionLevelDiffers() = runTest {
        val largeProbe = Probe(large, buildJsonObject { put("apiKey", "large-key") })
        val runtime = host(largeProbe = largeProbe, thinkingLevel = "off")
        runtime.reloadPlugins(listOf(plugin { PluginRouteChoice(largeKey, "high") }))
        val reply = runtime.prompt("route high").messages.last { it.role == "assistant" }
        assertEquals("large", reply.fields.string("model"))
        assertEquals("high", reply.fields.string("thinkingLevel"))
        assertEquals("high", largeProbe.requests.single().thinkingLevel)
        assertEquals(JsonPrimitive("large-key"), largeProbe.requests.single().options["apiKey"])
        assertEquals("router", runtime.state.model.provider)
        assertEquals("off", runtime.state.thinkingLevel)
        assertEquals(50_000, runtime.stats().contextUsage?.contextWindow)
        runtime.close()
    }

    @Test fun lookupAndCompactionUseOnlyApprovedPhysicalWindows() = runTest {
        val summaries = mutableListOf<String>()
        val events = mutableListOf<CompactionEvent>()
        var largeCalls = 0
        val largeStream = ModelStream { _, _ ->
            largeCalls++
            when (largeCalls) {
                1 -> Message.assistant(large, listOf(textBlock("first")))
                2 -> Message.assistant(large, emptyList(), StopReason.ERROR, error = "prompt is too long")
                else -> Message.assistant(large, listOf(textBlock("recovered")))
            }
        }
        val runtime = host(
            targets = listOf(
                HostModelTarget(small, Probe(small, JsonObject(emptyMap())).stream, JsonObject(emptyMap())),
                HostModelTarget(large, largeStream, buildJsonObject { put("apiKey", "large-key") }),
            ),
            compaction = compactPolicy(summaries),
        )
        runtime.subscribeCompaction { events += it }
        runtime.reloadPlugins(listOf(plugin { PluginRouteChoice(largeKey, "high") }))
        assertEquals("first", runtime.prompt("prior").messages.last { it.role == "assistant" }.text)
        val recovered = runtime.prompt("overflow").messages.last { it.role == "assistant" }
        assertEquals("recovered", recovered.text)
        assertEquals("high", recovered.fields.string("thinkingLevel"))
        assertEquals(3, largeCalls)
        assertTrue(compacted(runtime))
        assertEquals(listOf(CompactionReason.OVERFLOW), events.filterIsInstance<CompactionEvent.Start>().map { it.reason })
        assertTrue(summaries.isNotEmpty())
        assertTrue(summaries.none { secret in it || "large-key" in it || "small-key" in it })
        assertEquals(50_000, runtime.stats().contextUsage?.contextWindow)
        runtime.close()
    }

    @Test fun thresholdCompactionRunsAfterRoutingToASmallerApprovedWindow() = runTest {
        val summaries = mutableListOf<String>()
        val events = mutableListOf<CompactionEvent>()
        var compactedBeforeSmall = false
        val smallStream = ModelStream { request, _ ->
            compactedBeforeSmall = events.any { it is CompactionEvent.End && it.reason == CompactionReason.THRESHOLD }
            Message.assistant(small, listOf(textBlock("small:${request.thinkingLevel}")))
        }
        val largeStream = ModelStream { _, _ ->
            Message.assistant(large, listOf(textBlock("y".repeat(8_000))))
        }
        var turns = 0
        val runtime = host(
            targets = listOf(
                HostModelTarget(small, smallStream, buildJsonObject { put("apiKey", "small-key") }),
                HostModelTarget(large, largeStream, buildJsonObject { put("apiKey", "large-key") }),
            ),
            compaction = compactPolicy(summaries),
        )
        runtime.subscribeCompaction { events += it }
        runtime.reloadPlugins(listOf(plugin {
            if (turns++ == 0) PluginRouteChoice(largeKey, "high") else PluginRouteChoice(smallKey, "high")
        }))
        runtime.prompt("hello")
        assertEquals(emptyList(), events.filterIsInstance<CompactionEvent.Start>())
        runtime.prompt("next")
        assertEquals(listOf(CompactionReason.THRESHOLD), events.filterIsInstance<CompactionEvent.Start>().map { it.reason })
        assertTrue(compactedBeforeSmall)
        assertTrue(summaries.none { secret in it || "large-key" in it || "small-key" in it })
        assertEquals("off", runtime.state.messages.last { it.role == "assistant" }.fields.string("thinkingLevel"))
        assertEquals("router", runtime.state.model.provider)
        runtime.close()
    }

    @Test fun cancelDuringRoutedCompactionDoesNotLeakSecretsOrKeepTheHostOpenToLateWork() = runTest(timeout = 8.seconds) {
        val entered = CompletableDeferred<Unit>()
        val runtime = host(compaction = compactPolicy(hang = entered), thinkingLevel = "off")
        runtime.reloadPlugins(listOf(plugin { PluginRouteChoice(smallKey, "high") }))
        val pending = async { runtime.prompt("x".repeat(8_000)) }
        entered.await()
        val attempt = assertNotNull(runtime.attempts.value)
        assertTrue(runtime.stop(attempt))
        val stopped = runCatching { pending.await() }
        assertTrue(stopped.isFailure || stopped.getOrNull()?.aborted == true)
        assertFalse(runtime.lastPluginError.value.orEmpty().contains(secret))
        runtime.close()
    }

    @Test fun automaticCompactionSummarizesOnlyOnTheNewlyApprovedSmallWindow() = runTest {
        val smallSeen = mutableListOf<ModelRequest>()
        val largeSeen = mutableListOf<ModelRequest>()
        val events = mutableListOf<CompactionEvent>()
        var trapped = 0
        var turns = 0
        val runtime = host(
            trap = { trapped++ },
            targets = listOf(
                recording(small, "small-key", smallSeen),
                recording(large, "large-key", largeSeen) { request ->
                    Message.assistant(large, listOf(textBlock(if (summary(request)) "summary" else "y".repeat(8_000))))
                },
            ),
            automaticCompaction = autoCompact,
        )
        runtime.subscribeCompaction { events += it }
        runtime.reloadPlugins(listOf(plugin {
            if (turns++ == 0) PluginRouteChoice(largeKey, "high") else PluginRouteChoice(smallKey, "high")
        }))
        runtime.prompt("hello")
        assertEquals(emptyList(), events.filterIsInstance<CompactionEvent.Start>())
        runtime.prompt("next")
        val summaries = smallSeen.filter(::summary)
        assertEquals(listOf(CompactionReason.THRESHOLD), events.filterIsInstance<CompactionEvent.Start>().map { it.reason })
        assertTrue(compacted(runtime))
        assertTrue(summaries.isNotEmpty())
        summaries.forEach { assertApprovedSummary(it, small, "small-key") }
        assertTrue(summaries.none { request ->
            request.messages.any { secret in it.text || "large-key" in it.text || "small-key" in it.text }
        })
        assertTrue(largeSeen.none(::summary))
        assertEquals(1, largeSeen.size)
        assertEquals(JsonPrimitive("large-key"), largeSeen.single().options["apiKey"])
        assertTrue(smallSeen.any { !summary(it) })
        assertEquals(JsonPrimitive("small-key"), smallSeen.last { !summary(it) }.options["apiKey"])
        assertEquals(0, trapped)
        assertEquals("router", runtime.state.model.provider)
        runtime.close()
    }

    @Test fun splitTurnAutomaticSummariesShareTheApprovedPhysicalRoute() = runTest {
        val smallSeen = mutableListOf<ModelRequest>()
        val largeSeen = mutableListOf<ModelRequest>()
        var routes = 0
        val runtime = host(
            targets = listOf(
                recording(small, "small-key", smallSeen),
                recording(large, "large-key", largeSeen),
            ),
            automaticCompaction = autoCompact,
        )
        runtime.reloadPlugins(listOf(plugin {
            when (++routes) {
                1, 2 -> PluginRouteChoice(largeKey, "high")
                3 -> PluginRouteChoice(smallKey, "high")
                else -> PluginRouteChoice(largeKey, "high")
            }
        }))
        runtime.prompt("first")
        runtime.prompt("second")
        val result = runtime.compact()
        val summaries = smallSeen.filter(::summary)
        assertNotNull(result)
        assertEquals(2, summaries.size)
        summaries.forEach { assertApprovedSummary(it, small, "small-key") }
        assertTrue(largeSeen.none(::summary))
        assertEquals(2, largeSeen.size)
        assertEquals(3, routes)
        runtime.close()
    }

    @Test fun cancelOrRejectedAutomaticSummaryDoesNotEscalateCredentials() = runTest(timeout = 8.seconds) {
        val entered = CompletableDeferred<Unit>()
        val smallSeen = mutableListOf<ModelRequest>()
        val largeSeen = mutableListOf<ModelRequest>()
        var turns = 0
        val hanging = host(
            targets = listOf(
                recording(small, "small-key", smallSeen) { request ->
                    if (summary(request)) {
                        entered.complete(Unit)
                        request.signal.awaitAbort()
                        Message.assistant(small, emptyList(), StopReason.ABORTED)
                    } else Message.assistant(small, listOf(textBlock("small")))
                },
                recording(large, "large-key", largeSeen) { request ->
                    Message.assistant(large, listOf(textBlock(if (summary(request)) "summary" else "y".repeat(8_000))))
                },
            ),
            automaticCompaction = autoCompact,
            thinkingLevel = "off",
        )
        hanging.reloadPlugins(listOf(plugin {
            if (turns++ == 0) PluginRouteChoice(largeKey, "high") else PluginRouteChoice(smallKey, "high")
        }))
        hanging.prompt("hello")
        val pending = async { hanging.prompt("next") }
        entered.await()
        assertTrue(hanging.stop(assertNotNull(hanging.attempts.value)))
        val stopped = runCatching { pending.await() }
        assertTrue(stopped.isFailure || stopped.getOrNull()?.aborted == true)
        assertTrue(smallSeen.filter(::summary).all { it.options["apiKey"] == JsonPrimitive("small-key") })
        assertTrue(largeSeen.none(::summary))
        assertFalse(hanging.lastPluginError.value.orEmpty().contains(secret))
        hanging.close()

        val rejectedSmall = mutableListOf<ModelRequest>()
        val rejectedLarge = mutableListOf<ModelRequest>()
        val rejected = host(
            targets = listOf(
                recording(small, "small-key", rejectedSmall),
                recording(large, "large-key", rejectedLarge),
            ),
            automaticCompaction = autoCompact,
        )
        rejected.reloadPlugins(listOf(plugin { PluginRouteChoice(largeKey, "high") }))
        rejected.prompt("first")
        rejected.prompt("second")
        rejected.reloadPlugins(listOf(plugin { error("router unavailable $secret") }))
        val failed = runCatching { rejected.compact() }
        assertTrue(failed.isFailure)
        assertFalse(failed.exceptionOrNull()?.message.orEmpty().contains(secret))
        assertEquals("virtual model routing failed", rejected.lastPluginError.value)
        assertTrue(rejectedSmall.none(::summary) && rejectedLarge.none(::summary))
        assertEquals(2, rejectedLarge.size)
        assertTrue(rejectedSmall.isEmpty())
        rejected.close()
    }
}
