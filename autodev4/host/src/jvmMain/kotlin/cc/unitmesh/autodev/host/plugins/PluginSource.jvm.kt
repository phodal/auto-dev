package cc.unitmesh.autodev.host.plugins

actual fun supportedPluginFormats(): Set<PluginFormat> = setOf(PluginFormat.BUNDLED, PluginFormat.JVM_SERVICE)
