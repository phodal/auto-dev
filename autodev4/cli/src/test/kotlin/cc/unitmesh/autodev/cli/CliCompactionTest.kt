package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.coding.compaction.DEFAULT_COMPACTION_SETTINGS
import cc.unitmesh.autodev.coding.compaction.shouldCompact
import cc.unitmesh.autodev.coding.session.SessionTreeNode
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import javax.tools.ToolProvider
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CliCompactionTest {
    private val secret = "compact-secret-xyz"
    private val options = buildJsonObject { put("apiKey", secret) }

    @Test fun piThresholdDefaultsStayUnchangedWithoutADeclaredWindow() {
        assertEquals(16384, DEFAULT_COMPACTION_SETTINGS.reserveTokens)
        assertEquals(20000, DEFAULT_COMPACTION_SETTINGS.keepRecentTokens)
        val settings = DEFAULT_COMPACTION_SETTINGS.copy(reserveTokens = 10000)
        assertTrue(shouldCompact(95000, 100000, settings))
        assertFalse(shouldCompact(89000, 100000, settings))
        val cli = arguments("--workspace", ".", "hello")
        val model = physical("http://127.0.0.1:9/v1")
        val limits = cli.resolveLimits(model)
        assertNull(limits.contextWindow)
        assertEquals(DEFAULT_COMPACTION_SETTINGS.reserveTokens, limits.reserveTokens)
        assertEquals(DEFAULT_COMPACTION_SETTINGS.keepRecentTokens, limits.keepRecentTokens)
        assertNull(limits.settings())
    }

    @Test fun flagsOverrideConfigAndRejectGuessedOrInvalidWindows() {
        val model = physical("http://127.0.0.1:9/v1").withContextWindow(50_000)
        val cli = arguments(
            "--context-window", "100", "--reserve-tokens", "10", "--keep-recent-tokens", "1", "hello",
        )
        val limits = cli.resolveLimits(model, CompactionLimits(contextWindow = 50_000, reserveTokens = 16, keepRecentTokens = 8))
        assertEquals(100, limits.contextWindow)
        assertEquals(10, limits.reserveTokens)
        assertEquals(1, limits.keepRecentTokens)
        assertEquals(label("invalidCompaction"), assertFailsWith<IllegalArgumentException> {
            arguments("--context-window", "0", "hello")
        }.message)
        assertEquals(label("invalidCompaction"), assertFailsWith<IllegalArgumentException> {
            arguments("--reserve-tokens", "nope", "hello")
        }.message)
        val dir = Files.createTempDirectory("cli-compact-offline-")
        try {
            dir.resolve("plugins.json").writeText("""{"plugins":[{"id":"ops","jar":"plugin.jar"}]}""")
            assertEquals(label("offlineSession"), assertFailsWith<IllegalArgumentException> {
                Arguments(
                    listOf(
                        "--plugins", dir.resolve("plugins.json").toString(), "--list-commands",
                        "--context-window", "100",
                    ),
                    ByteArrayInputStream(ByteArray(0)),
                )
            }.message)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun missingWindowKeepsTheCurrentCliSessionUncompacted() = runBlocking {
        withServer(usage = 95) { server, requests, _ ->
            open(server, window = null).use { opened ->
                val answer = opened.prompt("hello").messages.last { it.role == "assistant" }
                assertEquals("stop", answer.fields.string("stopReason"))
                assertEquals(1, requests.size)
                assertFalse(compacted(opened.runtime.tree()))
                assertNull(opened.runtime.stats().contextUsage)
                assertFalse(requests.single().body.contains(secret))
                assertEquals("Bearer $secret", requests.single().auth)
            }
        }
    }

    @Test fun declaredSmallWindowCompactsOnTheSameAuthorizedRoute() = runBlocking {
        withServer(usage = 95) { server, requests, _ ->
            open(server, window = 100, reserve = 10, keep = 1).use { opened ->
                val answer = opened.prompt("hello").messages.last { it.role == "assistant" }
                assertEquals("stop", answer.fields.string("stopReason"))
                assertTrue(answer.text.startsWith("ok"))
                assertTrue(compacted(opened.runtime.tree()))
                assertEquals(100, opened.runtime.stats().contextUsage?.contextWindow)
                val summaries = requests.filter { it.summary }
                assertTrue(summaries.isNotEmpty())
                for (request in requests) {
                    assertEquals("Bearer $secret", request.auth)
                    assertFalse(request.body.contains(secret))
                    assertEquals("caller", request.json.string("model"))
                }
                assertTrue(sessionText(opened.home).none { secret in it })
            }
        }
    }

    @Test fun cancelDuringCompactionUsesTheActiveAttemptSignal() = runBlocking {
        withTimeout(8_000) {
            val hang = CountDownLatch(1)
            withServer(usage = 95, hangSummary = hang) { server, _, started ->
                open(server, window = 100, reserve = 10, keep = 1).use { opened ->
                    val pending = async(Dispatchers.Default) { opened.prompt("hello") }
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    val attempt = assertNotNull(opened.runtime.attempts.value)
                    assertTrue(opened.runtime.stop(attempt))
                    hang.countDown()
                    val result = pending.await()
                    assertTrue(result.aborted || result.messages.lastOrNull()?.fields?.string("stopReason") == "aborted")
                    assertFalse(compacted(opened.runtime.tree()))
                }
            }
        }
    }

    @Test fun virtualRoutingInheritsTheDeclaredWindowAndSummarizesThePhysicalTarget() = runBlocking {
        withServer(usage = 95) { server, requests, _ ->
            val temp = Files.createTempDirectory("cli-compact-route-").toRealPath()
            try {
                val root = Files.createDirectory(temp.resolve("workspace"))
                val home = temp.resolve("state")
                val jar = compileRouter(temp.resolve("plugin"))
                val manifest = temp.resolve("plugins.json")
                manifest.writeText(
                    """
                    {"plugins":[{"id":"router","jar":"${temp.relativize(jar)}","virtualModels":[{"provider":"router","id":"auto"}]}],
                     "routing":{"provider":"router","id":"auto","targets":["small","large"],"thinkingLevel":"high"}}
                    """.trimIndent()
                )
                val caller = physical("http://127.0.0.1:${server.address.port}/v1", reasoning = true)
                val bound = bindPluginRouting(
                    PluginRouting("router", "auto", listOf("small", "large"), "high"),
                    caller.withContextWindow(100),
                    options,
                )
                assertEquals("0", bound.model.fields.string("contextWindow"))
                assertTrue(bound.targets.all { it.model.fields.string("contextWindow") == "100" })
                val cli = Arguments(
                    listOf(
                        "--plugins", manifest.toString(), "--workspace", root.toString(),
                        "--state-dir", home.toString(), "--no-resources",
                        "--context-window", "100", "--reserve-tokens", "10", "--keep-recent-tokens", "1",
                        "hello",
                    ),
                    ByteArrayInputStream(ByteArray(0)),
                )
                cli.openAgent(root, "route", caller, options).use { agent ->
                    val answer = agent.prompt("route").messages.last { it.role == "assistant" }
                    assertEquals("large", answer.fields.string("model"))
                    assertTrue(compacted(agent.runtime.tree()))
                    val summaries = requests.filter { it.summary }
                    assertTrue(summaries.isNotEmpty())
                    assertTrue(summaries.all { it.json.string("model") == "large" })
                    assertTrue(requests.none { secret in it.body })
                    assertTrue(requests.filter { !it.summary }.all { it.json.string("model") == "large" })
                }
            } finally {
                temp.toFile().deleteRecursively()
            }
        }
    }

    private fun arguments(vararg args: String) = Arguments(args.toList(), ByteArrayInputStream(ByteArray(0)))

    private fun physical(url: String, reasoning: Boolean = false) = Model(buildJsonObject {
        put("id", "caller")
        put("provider", "openai-compatible")
        put("api", "openai-completions")
        put("baseUrl", url)
        if (reasoning) put("reasoning", true)
    })

    private suspend fun open(
        server: HttpServer, window: Int?, reserve: Int? = null, keep: Int? = null,
    ): OpenedAgent {
        val temp = Files.createTempDirectory("cli-compact-").toRealPath()
        val root = Files.createDirectory(temp.resolve("workspace"))
        val home = temp.resolve("state")
        val flags = mutableListOf(
            "--workspace", root.toString(), "--state-dir", home.toString(), "--no-resources",
        )
        window?.let { flags += listOf("--context-window", it.toString()) }
        reserve?.let { flags += listOf("--reserve-tokens", it.toString()) }
        keep?.let { flags += listOf("--keep-recent-tokens", it.toString()) }
        flags += "hello"
        val cli = Arguments(flags, ByteArrayInputStream(ByteArray(0)))
        val agent = cli.openAgent(root, "s1", physical("http://127.0.0.1:${server.address.port}/v1"), options)
        return OpenedAgent(agent, temp, home)
    }

    private class OpenedAgent(
        private val agent: cc.unitmesh.autodev.host.jvm.LocalCodingAgent,
        private val temp: Path,
        val home: Path,
    ) : AutoCloseable {
        val runtime get() = agent.runtime
        suspend fun prompt(text: String) = agent.prompt(text)
        override fun close() {
            agent.close()
            temp.toFile().deleteRecursively()
        }
    }

    private data class Captured(val body: String, val auth: String?, val json: JsonObject, val summary: Boolean)

    private suspend fun withServer(
        usage: Int,
        hangSummary: CountDownLatch? = null,
        block: suspend (HttpServer, CopyOnWriteArrayList<Captured>, CountDownLatch) -> Unit,
    ) {
        val requests = CopyOnWriteArrayList<Captured>()
        val started = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.use {
                val body = it.requestBody.readAllBytes().decodeToString()
                val json = Json.parseToJsonElement(body).jsonObject
                val summary = body.contains("context summarization assistant")
                requests += Captured(body, it.requestHeaders.getFirst("Authorization"), json, summary)
                if (summary) {
                    started.countDown()
                    hangSummary?.await(5, TimeUnit.SECONDS)
                }
                val data = sse(if (summary) "checkpoint" else "ok-" + "x".repeat(64), if (summary) 8 else usage)
                    .encodeToByteArray()
                it.responseHeaders.add("Content-Type", "text/event-stream")
                it.sendResponseHeaders(200, data.size.toLong())
                it.responseBody.write(data)
            }
        }
        server.start()
        try {
            block(server, requests, started)
        } finally {
            hangSummary?.countDown()
            server.stop(0)
        }
    }

    private fun sse(text: String, promptTokens: Int): String {
        val json = buildJsonObject {
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("finish_reason", "stop")
                    put("delta", buildJsonObject { put("content", text) })
                })
            })
            put("usage", buildJsonObject {
                put("prompt_tokens", promptTokens)
                put("completion_tokens", 5)
                put("total_tokens", promptTokens + 5)
            })
        }
        return "data: $json\n\ndata: [DONE]\n\n"
    }

    private fun compacted(nodes: List<SessionTreeNode>): Boolean {
        fun walk(node: SessionTreeNode): Boolean =
            node.entry.string("type") == "compaction" || node.children.any(::walk)
        return nodes.any(::walk)
    }

    private fun sessionText(home: Path): List<String> {
        if (!Files.exists(home)) return emptyList()
        return Files.walk(home).use { paths ->
            paths.filter { Files.isRegularFile(it) }.map { Files.readString(it) }.toList()
        }
    }

    private fun compileRouter(root: Path): Path {
        Files.createDirectories(root)
        val source = root.resolve("CliRouter.java")
        source.writeText(
            """
            package example;
            import cc.unitmesh.autodev.host.jvm.plugins.JavaExtension;
            import cc.unitmesh.autodev.host.jvm.plugins.JavaExtensionApi;
            import kotlinx.serialization.json.Json;
            import kotlinx.serialization.json.JsonObject;
            import kotlinx.serialization.json.JsonPrimitive;
            public final class CliRouter implements JavaExtension {
                public String id() { return "router"; }
                public String version() { return "1"; }
                public void activate(JavaExtensionApi api) {
                    api.registerVirtualModel("router", "auto", requestJson -> {
                        JsonObject request = (JsonObject) Json.Default.parseToJsonElement(requestJson);
                        String level = ((JsonPrimitive) request.get("thinkingLevel")).getContent();
                        String id = "high".equals(level) ? "large" : "small";
                        return java.util.concurrent.CompletableFuture.completedFuture(
                            "{\"model\":{\"provider\":\"openai-compatible\",\"id\":\"" + id + "\"}}");
                    });
                }
            }
            """.trimIndent()
        )
        val output = root.resolve("classes")
        Files.createDirectories(output)
        val classpath = listOf(
            Class.forName("cc.unitmesh.autodev.host.jvm.plugins.JavaExtension"),
            Json::class.java, kotlinx.serialization.StringFormat::class.java, Unit::class.java,
        ).joinToString(File.pathSeparator) {
            Path.of(it.protectionDomain.codeSource.location.toURI()).toString()
        }
        val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler())
        assertEquals(
            0, compiler.run(null, null, null, "-proc:none", "-classpath", classpath, "-d", output.toString(), source.toString())
        )
        val jar = root.resolve("plugin.jar")
        val manifest = Manifest().apply { mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0" }
        JarOutputStream(Files.newOutputStream(jar), manifest).use { out ->
            fun entry(name: String, bytes: ByteArray) {
                out.putNextEntry(JarEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
            entry(
                "META-INF/services/cc.unitmesh.autodev.host.jvm.plugins.JavaExtension",
                "example.CliRouter".toByteArray(),
            )
            Files.walk(output).use { files ->
                files.filter { Files.isRegularFile(it) }.forEach { file ->
                    entry(output.relativize(file).toString().replace('\\', '/'), Files.readAllBytes(file))
                }
            }
        }
        return jar
    }
}
