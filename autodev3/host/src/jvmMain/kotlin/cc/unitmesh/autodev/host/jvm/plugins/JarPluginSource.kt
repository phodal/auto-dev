package cc.unitmesh.autodev.host.jvm.plugins

import cc.unitmesh.autodev.host.plugins.LoadedPlugin
import cc.unitmesh.autodev.host.plugins.PluginFormat
import cc.unitmesh.autodev.host.plugins.PluginSource
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.util.Enumeration
import java.util.ServiceConfigurationError
import java.util.ServiceLoader
import java.util.jar.Attributes
import java.util.jar.JarFile

/**
 * Opens one explicitly selected, self-contained local JAR after host grant checks.
 * Extensions run with full process privileges. Class loader isolation is not a sandbox.
 * Publish updates by atomic rename so each open copies one complete generation.
 */
fun jarPluginSource(id: String, jar: Path): PluginSource = PluginSource(id, PluginFormat.JVM_SERVICE) {
    require(jar.fileSystem === FileSystems.getDefault()) { "Expected a local JAR path" }
    val path = jar.toAbsolutePath()
    require(!path.toString().startsWith("\\\\") && Files.isRegularFile(path)) {
        "Expected a local regular file: $path"
    }

    // URLClassLoader resolves classes and resources lazily. Never point it at the mutable original.
    val snapshot = Files.createTempFile("autodev-plugin-", ".jar")
    var loader: ExtensionClassLoader? = null
    fun release() {
        try {
            loader?.close()
        } finally {
            Files.deleteIfExists(snapshot)
        }
    }

    try {
        Files.newOutputStream(snapshot).use { Files.copy(path, it) }
        JarFile(snapshot.toFile()).use { archive ->
            require(archive.manifest?.mainAttributes?.containsKey(Attributes.Name.CLASS_PATH) != true) {
                "Plugin JAR must not declare Class-Path"
            }
            // Older JDKs can also follow JAR index entries to other archives.
            require(archive.getEntry("META-INF/INDEX.LIST") == null) { "Plugin JAR must not use a JAR index" }
        }
        loader = ExtensionClassLoader(snapshot)
        val plugin = loader.extension().asHostPlugin()
        require(plugin.id == id) { "Expected plugin $id, found ${plugin.id}" }
        LoadedPlugin(plugin, ::release)
    } catch (failure: Throwable) {
        runCatching { release() }.onFailure(failure::addSuppressed)
        throw failure
    }
}

private class ExtensionClassLoader(snapshot: Path) :
    URLClassLoader(arrayOf(snapshot.toUri().toURL()), JavaExtension::class.java.classLoader) {

    // Share the host API, but never discover providers from the host class path.
    override fun getResources(name: String): Enumeration<URL> =
        if (name == "META-INF/services/${JavaExtension::class.java.name}") findResources(name)
        else super.getResources(name)

    fun extension(): JavaExtension = try {
        val providers = ServiceLoader.load(JavaExtension::class.java, this).stream().iterator()
        require(providers.hasNext()) { "Missing JavaExtension provider" }
        val provider = providers.next()
        require(!providers.hasNext()) { "Expected exactly one JavaExtension provider" }
        require(provider.type().classLoader === this) { "JavaExtension provider must belong to the plugin JAR" }
        provider.get()
    } catch (failure: ServiceConfigurationError) {
        throw IllegalArgumentException("Invalid JavaExtension provider: ${failure.message}", failure)
    }
}
