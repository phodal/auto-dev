package cc.unitmesh.autodev.host.jvm.plugins

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionHost
import cc.unitmesh.autodev.host.Permission
import cc.unitmesh.autodev.host.plugins.PluginDescriptor
import cc.unitmesh.autodev.host.plugins.PluginFormat
import cc.unitmesh.autodev.host.plugins.PluginGrant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import java.io.File
import java.net.URLClassLoader
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import javax.tools.ToolProvider
import kotlin.test.*

class JarPluginSourceTest {
    private val root = Files.createTempDirectory("jar-source-")
    private val jar = root.resolve("example.jar")
    private val source = jarPluginSource("example", jar)
    private val binding = ExecutionBinding("owner", "session", "local", root.toString())
    private val model = Model("fixture", "local", "test")

    // The Java fixture calls this from its constructor and disposal hook on the test thread.
    companion object {
        private val opened = ThreadLocal.withInitial { mutableListOf<URLClassLoader>() }
        private val disposed = ThreadLocal.withInitial { mutableListOf<String>() }

        @JvmStatic fun recordOpen(loader: ClassLoader) { opened.get().add(loader as URLClassLoader) }
        @JvmStatic fun recordDispose(version: String) { disposed.get().add(version) }
    }

    @AfterTest fun cleanup() {
        opened.remove()
        disposed.remove()
        root.toFile().deleteRecursively()
    }

    private fun host(stream: ModelStream = ModelStream { _, _ -> error("Unexpected model call") }) = ExecutionHost(
        binding, SessionManager.inMemory(binding.workspace, binding.sessionId), model,
        stream, emptyList(), Authorizer { Permission.Allow }, pluginGrants = listOf(PluginGrant(source.id))
    )

    private fun compile(version: String, id: String = "example", fail: Boolean = false, observer: Boolean = false) {
        val java = root.resolve("Example.java")
        Files.writeString(java, """
            package fixture;
            import cc.unitmesh.autodev.host.jvm.plugins.*;
            public class Example implements JavaExtension {
                public Example() { JarPluginSourceTest.recordOpen(getClass().getClassLoader()); }
                public String id() { return "$id"; }
                public String version() { return "$version"; }
                public void activate(JavaExtensionApi api) {
                    api.onDispose(() -> JarPluginSourceTest.recordDispose(Late.value()));
                    if ($fail) throw new IllegalStateException("activation failed");
                    if ($observer) api.on("agent_start", event -> {
                        try {
                            java.nio.file.Path root = java.nio.file.Path.of(api.getBinding().getWorkspace());
                            java.nio.file.Files.createFile(root.resolve("started"));
                            try {
                                Thread.sleep(15000);
                            } catch (InterruptedException stop) {
                                java.nio.file.Files.createFile(root.resolve("interrupted"));
                            }
                        } catch (java.io.IOException e) { throw new IllegalStateException(e); }
                    });
                }
                public static class Other extends Example {}
                public static class Late {
                    public static String value() { return "$version"; }
                }
            }
        """.trimIndent())
        val classpath = listOf(JavaExtension::class.java, javaClass).joinToString(File.pathSeparator) {
            Path.of(it.protectionDomain.codeSource.location.toURI()).toString()
        }
        val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler()) { "Tests require a JDK" }
        assertEquals(0, compiler.run(null, null, null, "-proc:none", "-classpath", classpath,
            "-d", root.toString(), java.toString()))
    }

    private fun publish(provider: String? = "fixture.Example", classPath: String? = null, index: Boolean = false) {
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            if (classPath != null) mainAttributes[Attributes.Name.CLASS_PATH] = classPath
        }
        // Overwrite the same inode so retaining a descriptor to the original cannot pass this test.
        JarOutputStream(Files.newOutputStream(jar), manifest).use { out ->
            fun entry(name: String, bytes: ByteArray) {
                out.putNextEntry(JarEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
            if (provider != null) {
                entry("META-INF/services/${JavaExtension::class.java.name}", provider.toByteArray())
            }
            if (index) entry("META-INF/INDEX.LIST", "JarIndex-Version: 1.0\n".toByteArray())
            Files.list(root.resolve("fixture")).use { files ->
                files.forEach { entry("fixture/${it.fileName}", Files.readAllBytes(it)) }
            }
        }
    }

    private fun URLClassLoader.assertReleased() {
        assertNull(findResource("fixture/Example.class"))
        assertTrue(Files.notExists(Path.of(getURLs().single().toURI())))
    }

    @Test fun stopInterruptsAnObserverBeforeReleasingItsJar() = runBlocking {
        compile("observer", observer = true)
        publish()
        val runtime = ExecutionHost(
            binding, SessionManager.inMemory(binding.workspace, binding.sessionId), model,
            ModelStream { _, _ -> Message.assistant(model, listOf(textBlock("done"))) },
            emptyList(), Authorizer { Permission.Allow },
            pluginGrants = listOf(PluginGrant(source.id, observeEvents = true))
        )
        runtime.reloadSources(listOf(source))
        val loader = opened.get().single()
        try {
            withTimeout(5000) {
                val run = async { runtime.prompt("wait") }
                while (!Files.exists(root.resolve("started"))) kotlinx.coroutines.delay(5)
                assertTrue(runtime.stop(assertNotNull(runtime.attempts.value)))
                assertTrue(run.await().aborted)
                assertTrue(Files.exists(root.resolve("interrupted")))
            }
        } finally {
            runtime.close()
        }
        loader.assertReleased()
        assertEquals(listOf("observer"), disposed.get())
    }

    @Test fun replacingTheSamePathPreservesBothLiveGenerations() = runTest {
        val first = host()
        val second = host()
        try {
            compile("v1")
            publish()
            val old = first.reloadSources(listOf(source))
            val original = opened.get().single()
            compile("v2")
            publish()
            second.reloadSources(listOf(source))
            Files.delete(jar)
            val replacement = opened.get().last()
            assertNotSame(original, replacement)
            assertEquals(listOf(PluginDescriptor("example", "v1", PluginFormat.JVM_SERVICE)), first.plugins)
            assertEquals(listOf(PluginDescriptor("example", "v2", PluginFormat.JVM_SERVICE)), second.plugins)
            assertTrue(old.dispose())
            assertEquals(listOf("v1"), disposed.get())
            original.assertReleased()
            assertNotNull(replacement.findResource("fixture/Example.class"))
            second.close()
            assertEquals(listOf("v1", "v2"), disposed.get())
            replacement.assertReleased()
        } finally {
            first.close()
            second.close()
        }
    }

    @Test fun failedActivationRollsBackAndReplacementWaitsForActiveAttempt() = runTest {
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val host = host(ModelStream { _, _ ->
            started.complete(Unit)
            resume.await()
            Message.assistant(model, listOf(textBlock("done")))
        })
        try {
            compile("v1")
            publish()
            val old = host.reloadSources(listOf(source))
            val original = opened.get().single()
            compile("broken", fail = true)
            publish()
            assertEquals("activation failed", assertFailsWith<IllegalStateException> {
                host.reloadSources(listOf(source))
            }.message)
            assertEquals("v1", host.plugins.single().version)
            assertEquals(listOf("broken"), disposed.get())
            opened.get().last().assertReleased()
            assertNotNull(original.findResource("fixture/Example.class"))

            compile("v2")
            publish()
            val running = async { host.prompt("wait") }
            val current = try {
                started.await()
                host.reloadSources(listOf(source)).also {
                    assertEquals("v1", host.plugins.single().version)
                    assertNotNull(original.findResource("fixture/Example.class"))
                    assertEquals(listOf("broken"), disposed.get())
                }
            } finally {
                resume.complete(Unit)
                running.await()
            }
            original.assertReleased()
            assertFalse(old.dispose())
            assertEquals("v2", host.plugins.single().version)
            assertTrue(current.dispose())
            assertTrue(host.plugins.isEmpty())
            opened.get().last().assertReleased()
            assertEquals(listOf("broken", "v1", "v2"), disposed.get())
        } finally {
            host.close()
        }
    }

    @Test fun rejectsInvalidIdentityAndReleasesBeforeReturningACandidate() = runTest {
        assertFailsWith<IllegalArgumentException> { jarPluginSource("bad@id", jar) }
        compile("1", "other")
        publish()
        assertFailsWith<IllegalArgumentException> { source.open(binding) }
        opened.get().single().assertReleased()
        compile(" ")
        publish()
        assertFailsWith<IllegalArgumentException> { source.open(binding) }
        assertEquals(2, opened.get().size)
        opened.get().last().assertReleased()
    }

    @Test fun requiresOneLocalProviderAndRejectsIndirectArchivesBeforeConstruction() = runTest {
        assertFailsWith<IllegalArgumentException> { jarPluginSource("example", root).open(binding) }
        compile("1")
        for (provider in listOf(null, "missing.Provider", JarParentExtension::class.java.name,
            "fixture.Example\nfixture.Example\$Other")) {
            publish(provider)
            assertFailsWith<IllegalArgumentException> { source.open(binding) }
        }
        publish(classPath = "https://example.invalid/other.jar")
        assertContains(assertFailsWith<IllegalArgumentException> { source.open(binding) }.message.orEmpty(), "Class-Path")
        publish(index = true)
        assertFailsWith<IllegalArgumentException> { source.open(binding) }
        FileSystems.newFileSystem(jar, emptyMap<String, Any>()).use { zip ->
            assertFailsWith<IllegalArgumentException> {
                jarPluginSource("example", zip.getPath("/fixture/Example.class")).open(binding)
            }
        }
        assertTrue(opened.get().isEmpty())
    }
}

// A JAR must not be able to nominate a provider from the host's class path.
class JarParentExtension : JavaExtension {
    override fun id() = "example"
    override fun version() = "parent"
    override fun activate(api: JavaExtensionApi) = Unit
}
