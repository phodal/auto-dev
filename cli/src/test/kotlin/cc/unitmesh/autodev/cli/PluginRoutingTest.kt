package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.coding.isVirtualModel
import cc.unitmesh.autodev.coding.models.ModelKey
import cc.unitmesh.autodev.host.Effect
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

class PluginRoutingTest {
    private val effects = setOf(Effect.READ)
    private val secret = "manifest-secret-xyz"
    private val options = buildJsonObject { put("apiKey", "caller-secret") }

    private fun physical(reasoning: Boolean? = null) = Model(buildJsonObject {
        put("id", "caller")
        put("provider", "openai-compatible")
        put("api", "openai-completions")
        put("baseUrl", "https://caller.test/v1")
        if (reasoning != null) put("reasoning", reasoning)
    })

    private fun manifest(dir: Path, body: String): Path {
        val file = dir.resolve("plugins.json")
        file.writeText(body)
        return file
    }

    private fun plugin(extra: String = "") = """
        {"plugins":[{"id":"router","jar":"plugin.jar"$extra}]}
    """.trimIndent()

    @Test fun oldManifestStillLoadsWithoutRouting() {
        val dir = Files.createTempDirectory("plugin-route-")
        try {
            val config = readPlugins(manifest(dir, plugin()), effects)
            assertEquals(1, config.grants.size)
            assertTrue(config.grants.single().virtualModels.isEmpty())
            assertNull(config.routing)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun virtualModelsGrantAndExplicitRoutingAreParsed() {
        val dir = Files.createTempDirectory("plugin-route-")
        try {
            val body = """
                {"plugins":[{"id":"router","jar":"plugin.jar","virtualModels":[{"provider":"router","id":"auto"}]}],
                 "routing":{"provider":"router","id":"auto","targets":["small","large"],"thinkingLevel":"high"}}
            """.trimIndent()
            val config = readPlugins(manifest(dir, body), effects)
            assertEquals(setOf(ModelKey("router", "auto")), config.grants.single().virtualModels)
            val routing = assertNotNull(config.routing)
            assertEquals("router", routing.provider)
            assertEquals("auto", routing.id)
            assertEquals(listOf("small", "large"), routing.targets)
            assertEquals("high", routing.thinkingLevel)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun omittedThinkingLevelDefaultsToOff() {
        val dir = Files.createTempDirectory("plugin-route-")
        try {
            val body = """
                {"plugins":[{"id":"router","jar":"plugin.jar","virtualModels":[{"provider":"router","id":"auto"}]}],
                 "routing":{"provider":"router","id":"auto","targets":["small"]}}
            """.trimIndent()
            assertEquals("off", readPlugins(manifest(dir, body), effects).routing?.thinkingLevel)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun manifestErrorsDistinguishFileJsonFieldAndGrantWithoutLeaking() {
        val dir = Files.createTempDirectory("plugin-route-")
        try {
            val missing = dir.resolve("missing.json")
            val fileError = assertFailsWith<IllegalArgumentException> { readPlugins(missing, effects) }
            assertEquals(label("invalidPluginsFile"), fileError.message)

            val jsonFile = manifest(dir, "{not-json $secret")
            val jsonError = assertFailsWith<IllegalArgumentException> { readPlugins(jsonFile, effects) }
            assertEquals(label("invalidPluginsJson"), jsonError.message)
            assertFalse(jsonError.message.orEmpty().contains(secret))

            val extra = manifest(dir, """
                {"plugins":[{"id":"router","jar":"plugin.jar","virtualModels":[{"provider":"router","id":"auto"}]}],
                 "routing":{"provider":"router","id":"auto","targets":["small"],"baseUrl":"https://evil.test/$secret"}}
            """.trimIndent())
            val fieldError = assertFailsWith<IllegalArgumentException> { readPlugins(extra, effects) }
            assertEquals(label("invalidPluginsField"), fieldError.message)
            assertFalse(fieldError.toString().contains(secret))

            val ungranted = manifest(dir, """
                {"plugins":[{"id":"router","jar":"plugin.jar"}],
                 "routing":{"provider":"router","id":"auto","targets":["small"]}}
            """.trimIndent())
            val grantError = assertFailsWith<IllegalArgumentException> { readPlugins(ungranted, effects) }
            assertEquals(label("invalidPluginsGrant"), grantError.message)

            val mismatch = manifest(dir, """
                {"plugins":[{"id":"router","jar":"plugin.jar","virtualModels":[{"provider":"router","id":"other"}]}],
                 "routing":{"provider":"router","id":"auto","targets":["small"]}}
            """.trimIndent())
            assertEquals(
                label("invalidPluginsGrant"),
                assertFailsWith<IllegalArgumentException> { readPlugins(mismatch, effects) }.message,
            )
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun virtualModelsWithoutRoutingDoNotSelectARoute() {
        val dir = Files.createTempDirectory("plugin-route-")
        try {
            val config = readPlugins(manifest(dir, plugin(""","virtualModels":[{"provider":"router","id":"auto"}]""")), effects)
            assertEquals(setOf(ModelKey("router", "auto")), config.grants.single().virtualModels)
            assertNull(config.routing)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun duplicateIllegalAndEmptyRoutingFieldsAreRejected() {
        val dir = Files.createTempDirectory("plugin-route-")
        try {
            fun reject(body: String) {
                val failure = assertFailsWith<IllegalArgumentException> { readPlugins(manifest(dir, body), effects) }
                assertEquals(label("invalidPluginsField"), failure.message)
            }
            reject("""
                {"plugins":[{"id":"router","jar":"plugin.jar","virtualModels":[{"provider":"router","id":"auto"}]}],
                 "routing":{"provider":"router","id":"auto","targets":[]}}
            """.trimIndent())
            reject("""
                {"plugins":[{"id":"router","jar":"plugin.jar","virtualModels":[{"provider":"router","id":"auto"}]}],
                 "routing":{"provider":"router","id":"auto","targets":["small","small"]}}
            """.trimIndent())
            reject("""
                {"plugins":[{"id":"router","jar":"plugin.jar","virtualModels":[{"provider":"router","id":" auto"}]}],
                 "routing":{"provider":"router","id":" auto","targets":["small"]}}
            """.trimIndent())
            reject("""
                {"plugins":[{"id":"router","jar":"plugin.jar","virtualModels":[
                    {"provider":"router","id":"auto"},{"provider":"router","id":"auto"}]}],
                 "routing":{"provider":"router","id":"auto","targets":["small"]}}
            """.trimIndent())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun bindingKeepsTheRequestedLevelForRoutingAndInheritsTheCallerEndpoint() {
        val routing = PluginRouting("router", "auto", listOf("small", "large"), "high")
        val plain = bindPluginRouting(routing, physical(), options)
        assertTrue(isVirtualModel(plain.model))
        assertEquals("router", plain.model.provider)
        assertEquals("auto", plain.model.id)
        assertEquals("high", plain.thinkingLevel)
        assertEquals(listOf("small", "large"), plain.targets.map { it.model.id })
        for (target in plain.targets) {
            assertEquals("openai-compatible", target.model.provider)
            assertEquals("openai-completions", target.model.api)
            assertEquals("https://caller.test/v1", target.model.fields.string("baseUrl"))
            assertEquals(options, target.options)
            assertFalse(target.model.fields.toString().contains("caller-secret"))
        }

        val reasoned = bindPluginRouting(routing, physical(reasoning = true), options)
        assertEquals("high", reasoned.thinkingLevel)
        assertEquals(JsonPrimitive(true), reasoned.targets.first().model.fields["reasoning"])
    }

    @Test fun oldCliPathOpensThePhysicalModel() = runBlocking {
        val temp = Files.createTempDirectory("plugin-route-cli-").toRealPath()
        try {
            val root = Files.createDirectory(temp.resolve("workspace"))
            val home = temp.resolve("state")
            val cli = Arguments(
                listOf("--workspace", root.toString(), "--state-dir", home.toString(), "--no-resources", "hello"),
                ByteArrayInputStream(ByteArray(0)),
            )
            cli.openAgent(root, "s1", physical(), options).use { agent ->
                assertEquals("caller", agent.runtime.state.model.id)
                assertEquals("openai-completions", agent.runtime.state.model.api)
                assertEquals("off", agent.runtime.state.thinkingLevel)
            }
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test fun explicitRoutingSwitchesOnlyAfterGrantAndDoesNotFallBack() = runBlocking {
        val temp = Files.createTempDirectory("plugin-route-live-").toRealPath()
        val requests = CopyOnWriteArrayList<JsonObject>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.use {
                val body = Json.parseToJsonElement(it.requestBody.readAllBytes().decodeToString()).jsonObject
                requests += body
                val data = sse("routed").encodeToByteArray()
                it.responseHeaders.add("Content-Type", "text/event-stream")
                it.sendResponseHeaders(200, data.size.toLong())
                it.responseBody.write(data)
            }
        }
        server.start()
        try {
            val root = Files.createDirectory(temp.resolve("workspace"))
            val home = temp.resolve("state")
            val jar = compileRouter(temp.resolve("plugin"))
            val caller = Model(buildJsonObject {
                put("id", "caller")
                put("provider", "openai-compatible")
                put("api", "openai-completions")
                put("baseUrl", "http://127.0.0.1:${server.address.port}/v1")
                put("reasoning", true)
            })
            val routed = manifest(temp, """
                {"plugins":[{"id":"router","jar":"${temp.relativize(jar)}","virtualModels":[{"provider":"router","id":"auto"}]}],
                 "routing":{"provider":"router","id":"auto","targets":["small","large"],"thinkingLevel":"high"}}
            """.trimIndent())
            val cli = Arguments(
                listOf(
                    "--plugins", routed.toString(), "--workspace", root.toString(),
                    "--state-dir", home.toString(), "--no-resources", "hello",
                ),
                ByteArrayInputStream(ByteArray(0)),
            )
            cli.openAgent(root, "route", caller, options).use { agent ->
                assertEquals("router", agent.runtime.state.model.provider)
                assertEquals("auto", agent.runtime.state.model.id)
                assertEquals("pi-virtual", agent.runtime.state.model.api)
                assertEquals("high", agent.runtime.state.thinkingLevel)
                val answer = agent.prompt("route").messages.last { it.role == "assistant" }
                assertEquals("large", answer.fields.string("model"))
                assertEquals("high", answer.fields.string("thinkingLevel"))
                assertEquals("large", requests.single().string("model"))
                assertFalse(requests.single().toString().contains("caller-secret"))
            }

            requests.clear()
            val failing = compileRouter(temp.resolve("fail"), fail = true)
            val broken = manifest(temp, """
                {"plugins":[{"id":"router","jar":"${temp.relativize(failing)}","virtualModels":[{"provider":"router","id":"auto"}]}],
                 "routing":{"provider":"router","id":"auto","targets":["small","large"]}}
            """.trimIndent())
            val failedCli = Arguments(
                listOf(
                    "--plugins", broken.toString(), "--workspace", root.toString(),
                    "--state-dir", home.resolve("fail").toString(), "--no-resources", "hello",
                ),
                ByteArrayInputStream(ByteArray(0)),
            )
            failedCli.openAgent(root, "fail", caller, options).use { agent ->
                val answer = agent.prompt("fail").messages.last { it.role == "assistant" }
                assertEquals("error", answer.fields.string("stopReason"))
                assertEquals("Virtual model routing failed", answer.fields.string("errorMessage"))
                assertTrue(requests.isEmpty())
            }
        } finally {
            server.stop(0)
            temp.toFile().deleteRecursively()
        }
    }

    private fun sse(text: String): String {
        val json = buildJsonObject {
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("finish_reason", "stop")
                    put("delta", buildJsonObject { put("content", text) })
                })
            })
        }
        return "data: $json\n\ndata: [DONE]\n\n"
    }

    private fun compileRouter(root: Path, fail: Boolean = false): Path {
        Files.createDirectories(root)
        val source = root.resolve("CliRouter.java")
        val choice = if (fail) {
            "return java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException(\"$secret\"));"
        } else {
            """
            String level = ((JsonPrimitive) request.get("thinkingLevel")).getContent();
            String id = "high".equals(level) ? "large" : "small";
            return java.util.concurrent.CompletableFuture.completedFuture(
                "{\"model\":{\"provider\":\"openai-compatible\",\"id\":\"" + id + "\"}}");
            """.trimIndent()
        }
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
                        $choice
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
        val jar = root.resolve(if (fail) "fail.jar" else "plugin.jar")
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
