package cc.unitmesh.autodev.host.jvm.plugins

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionHost
import cc.unitmesh.autodev.host.Permission
import cc.unitmesh.autodev.host.plugins.PluginGrant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JavaCommandTest {
    private val binding = ExecutionBinding("owner", "session", "local", "/workspace")
    private val model = Model("fixture", "local", "test")

    private fun host(
        commands: Set<String> = setOf("echo"),
        prompts: MutableList<String> = mutableListOf(),
    ) = ExecutionHost(
        binding, SessionManager.inMemory(binding.workspace, binding.sessionId), model,
        ModelStream { request, _ ->
            prompts.add(request.messages.last().text)
            Message.assistant(model, listOf(textBlock("model")))
        },
        emptyList(), Authorizer { Permission.Allow },
        pluginGrants = listOf(PluginGrant(id = "commands", commands = commands))
    )

    private fun plugin(install: JavaExtensionApi.() -> Unit) = object : JavaExtension {
        override fun id() = "commands"
        override fun version() = "1"
        override fun activate(api: JavaExtensionApi) = api.install()
    }.asHostPlugin()

    @Test fun explicitInvokeListsTheCommandAndReturnsHandlerText() = runBlocking {
        val prompts = mutableListOf<String>()
        val runtime = host(prompts = prompts)
        val seen = mutableListOf<JavaCommandCall>()
        runtime.reloadPlugins(listOf(plugin {
            registerCommand("echo", "Return the command arguments") { call ->
                seen.add(call)
                CompletableFuture.completedFuture(call.args.ifEmpty { "empty" })
            }
        }))
        val listed = runtime.commands.single()
        assertEquals("echo", listed.name)
        assertEquals("Return the command arguments", listed.description)
        assertEquals("commands", listed.pluginId)
        assertEquals("1", listed.version)
        assertTrue(runtime.state.tools.none { it.name == "echo" })
        assertEquals("hello world", runtime.invokeCommand("echo", "hello world"))
        assertEquals("empty", runtime.invokeCommand("echo"))
        assertEquals(binding, seen.first().binding)
        assertEquals("hello world", seen.first().args)
        assertNotNull(seen.first().attemptId)
        assertFalse(seen.first().isAborted)
        assertTrue(prompts.isEmpty())
        runtime.close()
    }

    @Test fun promptAndModelTurnsNeverDispatchRegisteredCommands() = runBlocking {
        val prompts = mutableListOf<String>()
        val runtime = host(commands = setOf("testcmd"), prompts = prompts)
        var runs = 0
        runtime.reloadPlugins(listOf(plugin {
            registerCommand("testcmd", "Test command") {
                runs++
                CompletableFuture.completedFuture("ran")
            }
        }))
        val result = runtime.prompt("/testcmd hello world")
        assertEquals(0, runs)
        assertEquals(listOf("/testcmd hello world"), prompts)
        assertEquals("model", result.messages.last().text)
        assertEquals("ran", runtime.invokeCommand("testcmd", "hello world"))
        assertEquals(1, runs)
        runtime.close()
    }

    @Test fun grantsActivationLifetimeAndInvalidNamesAreEnforced() = runBlocking {
        val runtime = host(commands = emptySet())
        val handler = JavaCommand { CompletableFuture.completedFuture("no") }
        assertFailsWith<IllegalArgumentException> {
            runtime.reloadPlugins(listOf(plugin { registerCommand("echo", "Echo", handler) }))
        }
        val granted = host(commands = setOf("echo"))
        assertFailsWith<IllegalArgumentException> {
            granted.reloadPlugins(listOf(plugin { registerCommand(" ", "Echo", handler) }))
        }
        lateinit var api: JavaExtensionApi
        granted.reloadPlugins(listOf(plugin {
            api = this
            registerCommand("echo", "Echo") { CompletableFuture.completedFuture(it.args) }
        }))
        assertFailsWith<IllegalStateException> { api.registerCommand("echo", "late", handler) }
        assertEquals("ok", granted.invokeCommand("echo", "ok"))
        granted.close()
        runtime.close()
    }

    @Test fun failedHandlersAndCancelledStagesBecomeCommandErrors() = runBlocking {
        val runtime = host()
        suspend fun checkError(expected: String, handler: JavaCommand) {
            runtime.reloadPlugins(listOf(plugin { registerCommand("echo", "Echo", handler) }))
            val failure = assertFails { runtime.invokeCommand("echo", "x") }
            assertContains(failure.message.orEmpty() + failure.cause?.message.orEmpty(), expected)
        }
        checkError("assertion") { throw AssertionError("assertion") }
        checkError("linkage") { CompletableFuture.failedFuture(LinkageError("linkage")) }
        checkError("inline failure") { error("inline failure") }
        checkError("stage failure") {
            CompletableFuture<String>().also {
                it.completeExceptionally(CompletionException(IllegalStateException("stage failure")))
            }
        }
        checkError("Operation aborted") { CompletableFuture<String>().also { it.cancel(false) } }
        runtime.close()
    }

    @Test fun abortAndCallerCancellationBothCancelOutstandingWork() = runBlocking {
        val runtime = host()
        val started = CompletableDeferred<JavaCommandCall>()
        val future = CompletableFuture<String>()
        runtime.reloadPlugins(listOf(plugin {
            registerCommand("echo", "Echo") {
                started.complete(it)
                future
            }
        }))
        withTimeout(5000) {
            val run = async { runtime.invokeCommand("echo", "wait") }
            val call = started.await()
            run.cancelAndJoin()
            assertTrue(call.isAborted)
            assertTrue(future.isCancelled)
        }
        runtime.close()
    }

    @Test fun compiledExampleRegistersThroughTheJavaApiAndRunsOnTheHost() = runBlocking {
        val root = Files.createTempDirectory("java-command-")
        try {
            val source = exampleSource()
            val output = root.resolve("classes")
            Files.createDirectories(output)
            val classpath = listOf(JavaExtension::class.java, AbortSignal::class.java, javaClass)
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
            URLClassLoader(arrayOf(output.toUri().toURL()), JavaExtension::class.java.classLoader).use { loader ->
                val extension = loader.loadClass("example.CommandExtension").getDeclaredConstructor()
                    .newInstance() as JavaExtension
                val runtime = host()
                runtime.reloadPlugins(listOf(extension.asHostPlugin()))
                assertEquals("echo", runtime.commands.single().name)
                assertEquals("commands", runtime.commands.single().pluginId)
                assertEquals("1.0", runtime.commands.single().version)
                assertEquals("ping", runtime.invokeCommand("echo", "ping"))
                assertEquals(binding.workspace, runtime.invokeCommand("echo"))
                runtime.close()
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun exampleSource(): Path {
        val relative = Path.of("examples/plugins/java-command/CommandExtension.java")
        val starts = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
        return starts.map { it.resolve(relative) }.plus(starts.map { it.resolve("autodev3").resolve(relative) })
            .first { Files.isRegularFile(it) }
    }
}
