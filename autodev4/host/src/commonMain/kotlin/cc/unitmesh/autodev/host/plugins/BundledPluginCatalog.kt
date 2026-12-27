package cc.unitmesh.autodev.host.plugins

import cc.unitmesh.autodev.host.ExecutionHost
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

private val bundledReference = Regex("[A-Za-z0-9]+(?:[._-][A-Za-z0-9]+)*@[A-Za-z0-9]+(?:[._+-][A-Za-z0-9]+)*")

/**
 * Immutable index of declarations compiled into the application. Create per-activation
 * state inside the HostPlugin install block and release it with PluginScope.onDispose.
 */
class BundledPluginCatalog(plugins: List<HostPlugin>) {
    private val entries = buildMap {
        for (plugin in plugins) {
            val reference = "${plugin.id}@${plugin.version}"
            require(bundledReference.matches(reference)) { "Invalid bundled plugin id or version" }
            require(put(reference, plugin) == null) { "Duplicate bundled plugin: $reference" }
        }
    }

    val available: List<PluginDescriptor> get() = entries.values.map {
        PluginDescriptor(it.id, it.version, PluginFormat.BUNDLED)
    }

    /** Resolve an array such as ["audit@2.0.1"] against the exact registered keys, without activation. */
    fun sources(selectionJson: String): List<PluginSource> {
        val selection = Json.parseToJsonElement(selectionJson)
        require(selection is JsonArray) { "Expected a JSON array of bundled plugin references" }
        val selected = mutableSetOf<String>()
        return selection.mapIndexed { index, item ->
            require(item is JsonPrimitive && item.isString) {
                "Expected a bundled plugin id@version at index $index"
            }
            val plugin = requireNotNull(entries[item.content]) { "Unknown bundled plugin or version at index $index" }
            require(selected.add(plugin.id)) { "Duplicate plugin: ${plugin.id}" }
            PluginSource.bundled(plugin)
        }
    }

    /** Replace the complete plugin graph. Omitted plugins are disabled and [] unloads all plugins. */
    suspend fun reload(host: ExecutionHost, selectionJson: String): PluginHandle =
        host.reloadSources(sources(selectionJson))
}
