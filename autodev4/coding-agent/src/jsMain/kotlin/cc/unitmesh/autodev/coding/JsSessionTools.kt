package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.coding.session.JsSessionManager
import cc.unitmesh.autodev.coding.tools.*
import kotlin.js.json
import kotlinx.serialization.json.JsonObject

internal fun toolNames(value: dynamic): List<String>? =
    if (value == null) null else value.unsafeCast<Array<String>>().toList()

private fun sourceInfo(source: String, path: String) = json(
    "source" to source, "path" to path, "origin" to "top-level", "scope" to "temporary"
)

/** Keep executable JS objects on the host side. Selection and projection are shared with native callers. */
internal class JsSessionTools(private val options: dynamic, private val loaded: dynamic) {
    private data class Entry(val access: ToolAccess, val definition: dynamic, val source: dynamic)
    private val selection = options.toolSelection as? JsTrustedToolSelection
    private val plan = selection?.plan ?: ToolSelectionPlan(
        allowedToolNames = toolNames(options.allowedToolNames),
        excluded = toolNames(options.excludedToolNames).orEmpty(),
        initial = toolNames(options.initialActiveToolNames),
        usesDefaults = options.usesDefaultTools == true,
        defaultModifiers = toolNames(options.defaultToolModifiers).orEmpty(),
    )
    private val catalog = linkedMapOf<String, Entry>()
    private val base: Array<dynamic> = when {
        options.baseToolsOverride != null -> js("Object").values(options.baseToolsOverride)
        options.hostTools != null -> options.hostTools
        else -> options.agent.state.tools
    }
    private val baseNames = base.map { it.name as String }.toSet()
    private var extensions: Array<dynamic> = loaded?.extensions ?: js("[]")
    fun replaceExtensions(next: dynamic) {
        extensions = next?.extensions ?: js("[]")
    }
    private val custom: Array<dynamic> = options.customTools ?: js("[]")
    private val tools get() = catalog.values.map { it.access }
    var active: List<String> = emptyList()
        private set
    var hidden: Set<String> = emptySet()
        private set
    val callable get() = tools.filter { tool ->
        when (tool.exposure) {
            Exposure.DIRECT -> tool.name in active
            Exposure.DEFERRED, Exposure.CODEMODE -> true
            Exposure.MODEL_ONLY, Exposure.HIDDEN -> false
        }
    }.map { it.name }

    fun definition(name: String): dynamic = catalog[name]?.definition ?: undefined
    fun info(): Array<dynamic> = catalog.values.map { (access, tool, source) ->
        val item = js("Object").assign(json(), tool)
        js("Reflect").deleteProperty(item, "execute")
        item.sourceInfo = source
        item.exposure = access.exposure.value
        item
    }.toTypedArray()

    private fun branch(): List<JsonObject> =
        (options.sessionManager as? JsSessionManager)?.current()?.getBranch().orEmpty()

    private fun extensionTools() = tools.filter { it.name !in baseNames }

    fun restoreBranch(): Array<dynamic> = apply(
        plan.restore(branch(), extensionTools(), navigating = true) ?: active, userChange = false
    )

    fun defaults() = selection?.defaults()

    fun reload(before: List<String>?): Array<dynamic> =
        refresh(initial = false, reloaded = plan.reload(active, before, defaults()))

    fun prepare(): Array<dynamic> = apply(active, userChange = false)

    /** Call after prepareRun and before the model request so late MCP registration cannot revive restored tools. */
    fun clearPending() {
        plan.clearPending()
    }

    fun refresh(initial: Boolean, reloaded: List<String>? = null): Array<dynamic> {
        val previous = if (reloaded != null) emptySet() else
            tools.filter { it.activateOnRegistration }.map { it.name }.toSet()
        catalog.clear()
        val additions = mutableListOf<String>()
        fun register(tool: dynamic, source: dynamic, auto: Boolean) {
            val name = tool.name as String
            if (!plan.registers(name)) return
            val access = ToolAccess(name, Exposure.parse(tool.exposure as? String), tool.defaultActive != false)
            catalog[name] = Entry(access, tool, source)
            if (auto && name !in previous && access.activateOnRegistration) additions.add(name)
        }
        for (tool in base) register(tool, tool.sourceInfo ?: sourceInfo("builtin", "builtin:${tool.name}"), false)
        val seen = mutableSetOf<String>()
        for (extension in extensions) {
            if (extension.tools == null) continue
            val entries = js("Array").from(extension.tools.values()).unsafeCast<Array<dynamic>>()
            for (entry in entries) if (seen.add(entry.definition.name as String)) register(entry.definition, entry.sourceInfo, true)
        }
        for (tool in custom) register(tool, sourceInfo("sdk", "<sdk:${tool.name}>"), true)
        val requested = if (initial) toolNames(options.initialActiveToolNames)
            ?: toolNames(options.allowedToolNames) ?: toolNames(options.defaultToolNames)
            ?: base.map { it.name as String } else reloaded ?: active
        val restored = if (initial) plan.restore(branch(), extensionTools()) else null
        return apply(restored ?: plan.refresh(requested, tools, additions), userChange = false)
    }

    private fun loadout(declared: Array<dynamic>) = json(
            "declared" to declared,
            "registered" to catalog.values.map { it.definition }.toTypedArray(),
            "callable" to callable.map { definition(it) }.toTypedArray(),
            "getExposure" to { name: String -> catalog[name]?.access?.exposure?.value ?: "direct" },
            "getNamespace" to { name: String -> definition(name)?.namespace },
            "getPromptGuidelines" to { name: String -> definition(name)?.promptGuidelines ?: js("[]") }
    )

    fun directCallError(name: String, report: (String, String) -> Unit): String? {
        val declared = active.map { definition(it) }.toTypedArray()
        for (tool in declared) {
            if (tool.directCallError == null) continue
            try {
                val reason = tool.directCallError(name, loadout(declared))
                if (reason is String) return reason
            } catch (failure: dynamic) {
                report("direct_call_error", failure.message as? String ?: failure.toString())
            }
        }
        return null
    }

    fun select(requested: List<String>): Array<dynamic> = apply(requested, userChange = true)

    private fun apply(requested: List<String>, userChange: Boolean): Array<dynamic> {
        active = plan.select(tools, active, requested, userChange)
        val declared = active.map { definition(it) }.toTypedArray()
        val loadout = loadout(declared)
        val overrides = js("Object.create(null)")
        val omit = mutableSetOf<String>()
        for (tool in declared) {
            if (tool.prepareLoadout == null) continue
            val changes = tool.prepareLoadout(loadout) ?: continue
            if (changes.descriptions != null) js("Object").assign(overrides, changes.descriptions)
            omit.addAll(toolNames(changes.hiddenDeclarations).orEmpty())
        }
        hidden = omit
        return declared.map { tool ->
            val replacement = overrides[tool.name]
            if (replacement == null) tool else js("Object").assign(json(), tool, json("description" to replacement))
        }.toTypedArray()
    }
}
