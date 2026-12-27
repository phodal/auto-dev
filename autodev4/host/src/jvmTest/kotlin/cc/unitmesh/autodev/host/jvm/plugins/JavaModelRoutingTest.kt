package cc.unitmesh.autodev.host.jvm.plugins

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelRequest
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.coding.VirtualModelSpec
import cc.unitmesh.autodev.coding.createVirtualModel
import cc.unitmesh.autodev.coding.models.ModelKey
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionHost
import cc.unitmesh.autodev.host.Permission
import cc.unitmesh.autodev.host.jvm.LocalCodingAgent
import cc.unitmesh.autodev.host.plugins.HostModelTarget
import cc.unitmesh.autodev.host.plugins.HostPlugin
import cc.unitmesh.autodev.host.plugins.PluginGrant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JavaModelRoutingTest {
    private val binding = ExecutionBinding("owner", "session", "local", "/workspace")
    private val virtualKey = ModelKey("router", "auto")
    private val virtual = createVirtualModel(VirtualModelSpec("router", "auto", "Auto", thinkingLevels = listOf("off", "high")))
    private val small = physical("small")
    private val large = physical("large")
    private val topOptions = buildJsonObject { put("apiKey", "top-secret") }
    private val smallOptions = buildJsonObject { put("apiKey", "small-secret") }
    private val largeOptions = buildJsonObject { put("apiKey", "large-secret") }
    private val grant = PluginGrant("router", virtualModels = setOf(virtualKey))

    private fun physical(id: String, type: String = "chat") = Model(buildJsonObject {
        put("id", id)
        put("provider", "alpha")
        put("api", "memory")
        put("reasoning", true)
        put("type", type)
        put("baseUrl", "https://alpha.test")
    })

    private data class Dispatch(val request: ModelRequest)

    private fun host(
        targets: List<HostModelTarget>,
        grants: List<PluginGrant> = listOf(grant),
        thinkingLevel: String = "off",
        top: ModelStream = ModelStream { _, _ -> error("Top-level stream must not run") },
        model: Model = virtual,
    ) = ExecutionHost(
        binding, SessionManager.inMemory(binding.workspace, binding.sessionId), model, top,
        emptyList(), Authorizer { Permission.Allow },
        options = topOptions, thinkingLevel = thinkingLevel,
        pluginGrants = grants, modelTargets = targets,
    )

    private fun targets(seen: MutableList<Dispatch>) = listOf(
        HostModelTarget(small, ModelStream { request, _ ->
            seen.add(Dispatch(request))
            Message.assistant(small, listOf(textBlock("small")))
        }, smallOptions),
        HostModelTarget(large, ModelStream { request, _ ->
            seen.add(Dispatch(request))
            Message.assistant(large, listOf(textBlock("large")))
        }, largeOptions),
    )

    private fun plugin(install: JavaExtensionApi.() -> Unit) = object : JavaExtension {
        override fun id() = "router"
        override fun version() = "1"
        override fun activate(api: JavaExtensionApi) = api.install()
    }.asHostPlugin()

    private fun choice(id: String, thinking: String? = null) = buildString {
        append("""{"model":{"provider":"alpha","id":"$id"}""")
        if (thinking != null) append(""","thinkingLevel":"$thinking"""")
        append("}")
    }

    @Test fun registeredRouterSelectsAPhysicalTargetAndKeepsHostCredentials() = runBlocking {
        val seen = mutableListOf<Dispatch>()
        val requests = mutableListOf<JsonObject>()
        val runtime = host(targets(seen), thinkingLevel = "high")
        runtime.reloadPlugins(listOf(plugin {
            registerVirtualModel("router", "auto") { json ->
                requests.add(Json.parseToJsonElement(json).jsonObject)
                CompletableFuture.completedFuture(choice("large", "high"))
            }
        }))
        val result = runtime.prompt("route")
        assertEquals("large", result.messages.last().text)
        assertEquals("alpha", result.messages.last().fields.string("provider"))
        assertEquals("large", result.messages.last().fields.string("model"))
        assertEquals(1, seen.size)
        assertEquals(large, seen.single().request.model)
        assertEquals("high", seen.single().request.thinkingLevel)
        assertEquals(largeOptions, seen.single().request.options)
        assertEquals(JsonPrimitive("large-secret"), seen.single().request.options["apiKey"])
        val payload = requests.single()
        assertEquals(setOf("model", "thinkingLevel", "targets"), payload.keys)
        assertEquals("router", payload.getValue("model").jsonObject.string("provider"))
        assertEquals("auto", payload.getValue("model").jsonObject.string("id"))
        assertEquals("high", payload.string("thinkingLevel"))
        assertEquals(listOf("small", "large"), payload.getValue("targets").jsonArray.map { it.jsonObject.string("id") })
        assertFalse(payload.toString().contains("secret"))
        assertFalse(payload.toString().contains("messages"))
        assertFalse(payload.toString().contains("headers"))
        assertFalse(payload.toString().contains("baseUrl"))
        runtime.prompt("again")
        assertEquals(2, requests.size)
        assertEquals("large", requests[1].getValue("previous").jsonObject.getValue("model").jsonObject.string("id"))
        runtime.close()
    }

    @Test fun compiledExampleJarRoutesByThinkingLevel() = runBlocking {
        val root = Files.createTempDirectory("java-router-")
        try {
            val jar = compileExampleJar(root, exampleSource("java-router/RouterExtension.java"), "example.RouterExtension")
            val seen = mutableListOf<Dispatch>()
            val runtime = host(targets(seen), thinkingLevel = "high")
            runtime.reloadSources(listOf(jarPluginSource("router", jar)))
            assertEquals("router", runtime.plugins.single().id)
            assertEquals("large", runtime.prompt("high").messages.last().text)
            assertEquals(largeOptions, seen.single().request.options)
            runtime.close()

            val lowSeen = mutableListOf<Dispatch>()
            val low = host(targets(lowSeen), thinkingLevel = "off")
            low.reloadSources(listOf(jarPluginSource("router", jar)))
            assertEquals("small", low.prompt("low").messages.last().text)
            assertEquals(smallOptions, lowSeen.single().request.options)
            low.close()
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun reloadReplacesTheRouterAndKeepsThePreviousGenerationUntilIdle() = runBlocking {
        val seen = mutableListOf<Dispatch>()
        val runtime = host(targets(seen))
        val first = runtime.reloadPlugins(listOf(plugin {
            registerVirtualModel("router", "auto") { CompletableFuture.completedFuture(choice("small", "off")) }
        }))
        assertEquals("small", runtime.prompt("one").messages.last().text)
        val second = runtime.reloadPlugins(listOf(plugin {
            registerVirtualModel("router", "auto") { CompletableFuture.completedFuture(choice("large", "high")) }
        }))
        assertFalse(first.dispose())
        assertEquals("large", runtime.prompt("two").messages.last().text)
        assertEquals(listOf("small", "large"), seen.map { it.request.model.id })
        assertTrue(second.dispose())
        val failed = runCatching { runtime.prompt("three") }
        if (failed.isSuccess) assertEquals("error", failed.getOrThrow().messages.last().fields.string("stopReason"))
        assertEquals(2, seen.size)
        runtime.close()
    }

    @Test fun missingGrantUnknownTargetsAndIllegalChoicesAreRejected() = runBlocking<Unit> {
        val seen = mutableListOf<Dispatch>()
        val denied = host(targets(seen), grants = listOf(PluginGrant("router")))
        assertFailsWith<IllegalArgumentException> {
            denied.reloadPlugins(listOf(plugin {
                registerVirtualModel("router", "auto") { CompletableFuture.completedFuture(choice("small")) }
            }))
        }
        denied.close()

        val runtime = host(targets(seen))
        suspend fun reject(reply: String) {
            runtime.reloadPlugins(listOf(plugin {
                registerVirtualModel("router", "auto") { CompletableFuture.completedFuture(reply) }
            }))
            val failure = runtime.prompt("bad").messages.last()
            assertEquals("error", failure.fields.string("stopReason"))
            assertEquals("Virtual model routing failed", failure.fields.string("errorMessage"))
            assertTrue(seen.isEmpty())
        }
        reject(choice("missing"))
        reject("""{"model":{"provider":"router","id":"auto"}}""")
        reject("""{"model":{"provider":"alpha","id":"small"},"apiKey":"injected"}""")
        reject("""{"model":{"provider":"alpha","id":"small"},"headers":{"x":"1"}}""")
        reject("[]")
        runtime.close()

        assertFails {
            host(listOf(HostModelTarget(virtual, ModelStream { _, _ -> error("virtual") }, JsonObject(emptyMap()))))
        }
        assertFails {
            host(listOf(HostModelTarget(physical("image", "image"), ModelStream { _, _ -> error("image") })))
        }
        assertFails { host(emptyList()) }
        assertFails {
            host(targets(seen), model = small, top = ModelStream { request, _ ->
                Message.assistant(request.model, listOf(textBlock("physical")))
            })
        }
    }

    private class FatalVmError : VirtualMachineError("fatal route")

    @Test fun ordinaryFailuresAreRedactedAndFatalFailuresEscapeWithoutDispatch() = runBlocking {
        val seen = mutableListOf<Dispatch>()
        var attempts = 0
        val runtime = host(targets(seen), top = ModelStream { _, _ ->
            attempts++
            error("Top-level stream must not run")
        })
        suspend fun install(router: JavaModelRouter) {
            runtime.reloadPlugins(listOf(plugin { registerVirtualModel("router", "auto", router) }))
        }
        try {
            install { CompletableFuture.failedFuture(IllegalArgumentException("private reason")) }
            val failure = runtime.prompt("fail").messages.last()
            assertEquals("Virtual model routing failed", failure.fields.string("errorMessage"))
            assertFalse(failure.toString().contains("private reason"))
            assertFalse(runtime.lastPluginError.value.orEmpty().contains("private reason"))

            val fatal = FatalVmError()
            for (router in listOf(
                JavaModelRouter { throw fatal },
                JavaModelRouter { CompletableFuture.failedFuture(fatal) },
                JavaModelRouter { CompletableFuture.failedFuture(CompletionException(fatal)) },
            )) {
                install(router)
                assertEquals(fatal, assertFailsWith<FatalVmError> { runtime.prompt("fatal") })
            }
            runtime.reloadPlugins(listOf(HostPlugin("router", "fatal") {
                virtualModel(virtualKey) { throw fatal }
            }))
            assertFailsWith<FatalVmError> { runtime.prompt("fatal") }
            assertEquals(0, attempts)
            assertTrue(seen.isEmpty())

            install { CompletableFuture.completedFuture(choice("small")) }
            assertEquals("small", runtime.prompt("recover").messages.last().fields.string("model"))
            assertEquals(listOf("small"), seen.map { it.request.model.id })
        } finally {
            runtime.close()
        }
    }

    @Test fun abortCancelsTheJavaRouteAndThenUnloadsCleanly() = runBlocking {
        val seen = mutableListOf<Dispatch>()
        val runtime = host(targets(seen))
        val started = CompletableDeferred<String>()
        val future = CompletableFuture<String>()
        val handle = runtime.reloadPlugins(listOf(plugin {
            registerVirtualModel("router", "auto") { json ->
                started.complete(json)
                future
            }
        }))
        withTimeout(5000) {
            val run = async { runtime.prompt("wait") }
            val payload = started.await()
            assertFalse(payload.contains("signal"))
            assertTrue(runtime.stop(assertNotNull(runtime.attempts.value)))
            assertTrue(run.await().aborted)
            assertTrue(future.isCancelled)
        }
        assertTrue(seen.isEmpty())
        assertTrue(handle.dispose())
        assertTrue(runtime.plugins.isEmpty())
        runtime.close()
    }

    @Test fun localOpenPassesModelTargetsAndPreviousCommandJarsStillLoad() = runBlocking {
        val temp = Files.createTempDirectory("java-router-local-").toRealPath()
        try {
            val root = Files.createDirectory(temp.resolve("workspace"))
            val home = temp.resolve("state")
            val seen = mutableListOf<Dispatch>()
            LocalCodingAgent.open(
                root, home, virtual,
                stream = ModelStream { _, _ -> error("Top-level stream must not run") },
                pluginGrants = listOf(grant),
                modelTargets = targets(seen),
                loadProjectResources = false,
            ).use { local ->
                local.runtime.reloadSources(listOf(jarPluginSource("router", compileExampleJar(
                    temp.resolve("router"), exampleSource("java-router/RouterExtension.java"), "example.RouterExtension"
                ))))
                assertEquals("small", local.prompt("route").messages.last().text)
                assertEquals(smallOptions, seen.single().request.options)
            }

            val commandJar = compileExampleJar(
                temp.resolve("command"), exampleSource("java-command/CommandExtension.java"), "example.CommandExtension"
            )
            val commands = ExecutionHost(
                binding, SessionManager.inMemory(binding.workspace, binding.sessionId), small,
                ModelStream { _, _ -> error("no model") },
                emptyList(), Authorizer { Permission.Allow },
                pluginGrants = listOf(PluginGrant("commands", commands = setOf("echo"))),
            )
            commands.reloadSources(listOf(jarPluginSource("commands", commandJar)))
            assertEquals("ping", commands.invokeCommand("echo", "ping"))
            commands.close()
        } finally {
            temp.toFile().deleteRecursively()
        }
    }

    @Test fun activationLifetimeAndBlankKeysAreEnforced() = runBlocking {
        val runtime = host(targets(mutableListOf()))
        val router = JavaModelRouter { CompletableFuture.completedFuture(choice("small")) }
        assertFailsWith<IllegalArgumentException> {
            runtime.reloadPlugins(listOf(plugin { registerVirtualModel(" ", "auto", router) }))
        }
        lateinit var api: JavaExtensionApi
        runtime.reloadPlugins(listOf(plugin {
            api = this
            registerVirtualModel("router", "auto", router)
        }))
        assertFailsWith<IllegalStateException> { api.registerVirtualModel("router", "auto", router) }
        runtime.close()
    }

    private fun compileExampleJar(root: Path, source: Path, provider: String): Path {
        Files.createDirectories(root)
        val output = root.resolve("classes")
        Files.createDirectories(output)
        val classpath = listOf(
            JavaExtension::class.java, AbortSignal::class.java, javaClass, Json::class.java,
            kotlinx.serialization.StringFormat::class.java, Unit::class.java,
        )
            .joinToString(File.pathSeparator) {
                Path.of(it.protectionDomain.codeSource.location.toURI()).toString()
            }
        val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler()) { "Tests require a JDK" }
        assertEquals(
            0, compiler.run(
                null, null, null, "-proc:none", "-classpath", classpath,
                "-d", output.toString(), source.toString()
            )
        )
        val jar = root.resolve("plugin.jar")
        val manifest = Manifest().apply { mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0" }
        JarOutputStream(Files.newOutputStream(jar), manifest).use { out ->
            fun entry(name: String, bytes: ByteArray) {
                out.putNextEntry(JarEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
            entry("META-INF/services/${JavaExtension::class.java.name}", provider.toByteArray())
            Files.walk(output).use { files ->
                files.filter { Files.isRegularFile(it) }.forEach { file ->
                    entry(output.relativize(file).toString().replace('\\', '/'), Files.readAllBytes(file))
                }
            }
        }
        return jar
    }

    private fun exampleSource(relative: String): Path {
        val path = Path.of("examples/plugins").resolve(relative)
        val starts = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
        return starts.map { it.resolve(path) }.plus(starts.map { it.resolve("autodev4").resolve(path) })
            .first { Files.isRegularFile(it) }
    }
}
