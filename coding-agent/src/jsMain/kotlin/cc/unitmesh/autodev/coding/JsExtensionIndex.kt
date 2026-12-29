package cc.unitmesh.autodev.coding

import kotlin.js.json

/** Registry view of loaded extensions. Event dispatch and UI stay with the host. */
internal class JsExtensionIndex(
    val extensions: Array<dynamic>,
    val runtime: dynamic,
    val guard: () -> Unit,
    val hasUi: () -> Boolean,
) {
    private val commands = JsExtensionCommands(extensions, guard)
    private var shortcutDiagnostics: Array<dynamic> = emptyArray()

    fun api(): dynamic = json(
        "getExtensionPaths" to { getExtensionPaths() },
        "getAllRegisteredTools" to { getAllRegisteredTools() },
        "getToolDefinition" to { name: String -> getToolDefinition(name) },
        "resolveToolRenderers" to { name: String, base: dynamic -> resolveToolRenderers(name, base) },
        "getRegisteredCommands" to { commands.getRegisteredCommands() },
        "getCommand" to { name: String -> commands.getCommand(name) },
        "getCommandDiagnostics" to { commands.getCommandDiagnostics() },
        "getShortcuts" to { keybindings: dynamic -> getShortcuts(keybindings) },
        "getShortcutDiagnostics" to { getShortcutDiagnostics() },
        "getMessageRenderer" to { customType: String -> firstMapValue("messageRenderers", customType) },
        "getEntryRenderer" to { customType: String -> firstMapValue("entryRenderers", customType) },
        "getMarkdownTransformers" to { getMarkdownTransformers() },
        "getFlags" to { getFlags() },
        "setFlagValue" to { name: String, value: dynamic -> setFlagValue(name, value) },
        "getFlagValues" to { getFlagValues() },
    )

    private fun getExtensionPaths(): Array<String> {
        guard()
        return extensions.map { it.path as String }.toTypedArray()
    }

    private fun getAllRegisteredTools(): Array<dynamic> {
        guard()
        val tools = js("new Map()")
        for (extension in extensions) {
            for (tool in mapValues(extension?.tools)) {
                val name = tool?.definition?.name
                if (name != null && tools.has(name) != true) tools.set(name, tool)
            }
        }
        return js("Array").from(tools.values())
    }

    private fun getToolDefinition(toolName: String): dynamic {
        guard()
        for (extension in extensions) {
            val tools = extension?.tools
            if (tools != null && tools.has(toolName) == true) return tools.get(toolName).definition
        }
        return undefined
    }

    private fun resolveToolRenderers(toolName: String, base: dynamic): dynamic {
        guard()
        val resolvers = mutableListOf<dynamic>()
        for (extension in extensions) {
            val items = extension?.toolRenderers ?: continue
            for (resolver in js("Array").from(items).unsafeCast<Array<dynamic>>()) resolvers.add(resolver)
        }
        fun resolve(index: Int): dynamic =
            if (index < resolvers.size) resolvers[index](toolName) { resolve(index + 1) }
            else if (jsTypeOf(base) == "function") base() else undefined
        return resolve(0)
    }

    private fun getShortcuts(resolvedKeybindings: dynamic): dynamic {
        guard()
        shortcutDiagnostics = emptyArray()
        val builtin = builtinKeybindings(resolvedKeybindings)
        val shortcuts = js("new Map()")
        val diagnostics = mutableListOf<dynamic>()
        for (extension in extensions) {
            for (entry in mapEntries(extension?.shortcuts)) {
                val key = entry[0] as String
                val shortcut = entry[1]
                val normalized = key.lowercase()
                val builtIn = builtin.get(normalized)
                val path = (shortcut?.extensionPath ?: extension.path) as String
                if (builtIn?.restrictOverride == true) {
                    diagnostics.add(warning(
                        "Extension shortcut '$key' from $path conflicts with built-in shortcut. Skipping.",
                        path,
                    ))
                    continue
                }
                if (builtIn?.restrictOverride == false) {
                    diagnostics.add(warning(
                        "Extension shortcut conflict: '$key' is built-in shortcut for ${builtIn.keybinding} and $path. Using $path.",
                        path,
                    ))
                }
                val existing = shortcuts.get(normalized)
                if (existing != null) {
                    diagnostics.add(warning(
                        "Extension shortcut conflict: '$key' registered by both ${existing.extensionPath} and $path. Using $path.",
                        path,
                    ))
                }
                shortcuts.set(normalized, shortcut)
            }
        }
        shortcutDiagnostics = diagnostics.toTypedArray()
        if (!hasUi()) for (diagnostic in diagnostics) js("console").warn(diagnostic.message)
        return shortcuts
    }

    private fun getShortcutDiagnostics(): Array<dynamic> {
        guard()
        return shortcutDiagnostics
    }

    private fun firstMapValue(field: String, key: String): dynamic {
        guard()
        for (extension in extensions) {
            val values = if (extension == null) null else extension[field]
            if (values != null && jsTypeOf(values.has) == "function" && values.has(key) == true) {
                return values.get(key)
            }
        }
        return undefined
    }

    private fun getMarkdownTransformers(): Array<dynamic> {
        guard()
        val transformers = mutableListOf<dynamic>()
        for (extension in extensions) {
            val registration = extension?.markdownTransformer ?: continue
            val transformer = registration.transformer
            if (jsTypeOf(transformer) != "function") continue
            val types = registration.messageTypes
            transformers.add({ markdown: dynamic, context: dynamic ->
                if (allows(types, context?.messageType)) transformer(markdown, context) else markdown
            })
        }
        return transformers.toTypedArray()
    }

    private fun getFlags(): dynamic {
        guard()
        val flags = js("new Map()")
        for (extension in extensions) {
            for (entry in mapEntries(extension?.flags)) {
                val name = entry[0]
                if (flags.has(name) != true) flags.set(name, entry[1])
            }
        }
        return flags
    }

    private fun setFlagValue(name: String, value: dynamic) {
        guard()
        runtime.flagValues.set(name, value)
    }

    private fun getFlagValues(): dynamic {
        guard()
        return js("Reflect").construct(js("Map"), arrayOf<dynamic>(runtime.flagValues))
    }
}

private val reservedKeybindings = setOf(
    "app.interrupt", "app.clear", "app.exit", "app.suspend", "app.thinking.cycle",
    "app.model.cycleForward", "app.model.cycleBackward", "app.model.select",
    "app.tools.expand", "app.thinking.toggle", "app.editor.external",
    "app.message.copy", "app.message.followUp",
    "tui.input.submit", "tui.select.confirm", "tui.select.cancel",
    "tui.input.copy", "tui.editor.deleteToLineEnd",
)

private fun warning(message: String, path: String) =
    json("type" to "warning", "message" to message, "path" to path)

private fun mapValues(map: dynamic): Array<dynamic> {
    if (map == null || jsTypeOf(map.values) != "function") return emptyArray()
    return js("Array").from(map.values()).unsafeCast<Array<dynamic>>()
}

private fun mapEntries(map: dynamic): Array<dynamic> {
    if (map == null || jsTypeOf(map.entries) != "function") return emptyArray()
    return js("Array").from(map.entries()).unsafeCast<Array<dynamic>>()
}

private fun allows(types: dynamic, messageType: dynamic): Boolean {
    if (types == null) return false
    if (jsTypeOf(types.has) == "function") return types.has(messageType) == true
    if (js("Array").isArray(types) == true) {
        return js("Array").from(types).unsafeCast<Array<dynamic>>().any { it == messageType }
    }
    return false
}

private fun builtinKeybindings(resolved: dynamic): dynamic {
    val builtin = js("new Map()")
    if (resolved == null || jsTypeOf(resolved) != "object") return builtin
    for (keybinding in js("Object").keys(resolved).unsafeCast<Array<String>>()) {
        val keys = resolved[keybinding]
        if (keys == null) continue
        val keyList = if (js("Array").isArray(keys) == true) {
            keys.unsafeCast<Array<dynamic>>()
        } else arrayOf(keys)
        val restrict = keybinding in reservedKeybindings
        for (key in keyList) {
            val normalized = (key as String).lowercase()
            val existing = builtin.get(normalized)
            // A reserved action keeps the key even if a later non-reserved action shares it.
            if (existing?.restrictOverride == true && !restrict) continue
            builtin.set(normalized, json("keybinding" to keybinding, "restrictOverride" to restrict))
        }
    }
    return builtin
}
