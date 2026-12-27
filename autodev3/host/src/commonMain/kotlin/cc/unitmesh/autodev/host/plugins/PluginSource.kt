package cc.unitmesh.autodev.host.plugins

import cc.unitmesh.autodev.host.ExecutionBinding

/** The host chooses which artifact to open. The model and workspace cannot register a source. */
enum class PluginFormat { BUNDLED, JVM_SERVICE, JS_MODULE }

data class PluginDescriptor(val id: String, val version: String, val format: PluginFormat)

expect fun supportedPluginFormats(): Set<PluginFormat>

/** Release is invoked once, after plugin disposers, including for a rejected candidate. */
class LoadedPlugin(val plugin: HostPlugin, internal val release: () -> Unit = {})

/** Always open a fresh instance. The grant is validated before importing any external code. */
class PluginSource(
    val id: String,
    val format: PluginFormat,
    internal val open: suspend (ExecutionBinding) -> LoadedPlugin,
) {
    init { require(id.isNotBlank() && '@' !in id) { "Invalid plugin id" } }

    companion object {
        fun bundled(plugin: HostPlugin) = PluginSource(plugin.id, PluginFormat.BUNDLED) { LoadedPlugin(plugin) }
    }
}
