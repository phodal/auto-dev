package cc.unitmesh.autodev.coding.tools

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Transcript
import cc.unitmesh.autodev.ai.objects
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.coding.settings.applyToolModifiers
import cc.unitmesh.autodev.coding.settings.defaultToolNames
import cc.unitmesh.autodev.coding.settings.getToolListError
import cc.unitmesh.autodev.coding.settings.isToolModifier
import kotlinx.serialization.json.JsonObject

internal val mcpResourceTools = listOf("list_mcp_resources", "list_mcp_resource_templates", "read_mcp_resource")

internal fun isMcpToolName(name: String) = name.startsWith("mcp__") || name in mcpResourceTools

/** A session's registration limits are fixed. Settings and branch history only change activation. */
class ToolSelectionPlan(
    tools: List<String>? = null,
    private val noTools: String? = null,
    allowedToolNames: List<String>? = null,
    val excluded: List<String> = emptyList(),
    private val initial: List<String>? = null,
    usesDefaults: Boolean? = null,
    defaultModifiers: List<String> = emptyList(),
) {
    init {
        getToolListError(tools.orEmpty())?.let { throw IllegalArgumentException("Invalid tools option: $it") }
    }

    private val modifiers = tools?.takeIf { it.any(::isToolModifier) } ?: defaultModifiers
    private val explicit = tools?.takeUnless { it.any(::isToolModifier) }
    private val allow = explicit ?: when (noTools) {
        "all" -> applyToolModifiers(emptyList(), modifiers)
        else -> allowedToolNames
    }
    private val usesDefaults = usesDefaults ?: (noTools == null && allow == null && initial == null)
    private val declared = ToolSelection(allow, excluded)

    // The embedding host may also supply a registration ceiling. Never expand that grant.
    val allowed = when {
        allow?.isEmpty() == true -> emptyList()
        allowedToolNames == null -> allow
        explicit == null && noTools != "all" -> allowedToolNames
        allowedToolNames.none { '*' in it } -> allowedToolNames.filter(ToolSelection(allow)::allows)
        allow != null && allow.none { '*' in it } -> allow.filter(ToolSelection(allowedToolNames)::allows)
        else -> allowedToolNames
    }
    // Empty lists and mcp__ entries filter MCP tools. Any other allowlist keeps them registered.
    private val filtersMcp = allowed != null && (allowed.isEmpty() || allowed.any { it.startsWith("mcp__") })
    private val ceiling = ToolSelection(allowed, excluded)
    private val pending = linkedSetOf<String>()
    private var restored = emptySet<String>()

    private fun defaults(settings: List<String>?) =
        applyToolModifiers(if (noTools != null) emptyList() else settings ?: defaultToolNames, modifiers)

    fun registers(name: String): Boolean {
        if (!ToolSelection(excluded = excluded).allows(name)) return false
        if (allowed == null || ceiling.allows(name)) return true
        return !filtersMcp && isMcpToolName(name)
    }

    fun activatable(name: String, exposure: Exposure, toolSearchRegistered: Boolean): Boolean {
        if (allowed == null || ceiling.allows(name) || !isMcpToolName(name)) return true
        return exposure != Exposure.DIRECT && toolSearchRegistered
    }

    // Expand patterns against declarable tools in refresh, never against deferred registrations.
    fun startup(settings: List<String>?): List<String> =
        (initial ?: allow ?: defaults(settings)).filter { '*' !in it && registers(it) }

    fun retain(previous: List<String>) {
        pending.addAll(previous)
        restored = previous.toSet()
    }

    fun reload(previous: List<String>, before: List<String>?, after: List<String>?): List<String> {
        retain(previous)
        val added = if (usesDefaults) defaults(after) - defaults(before).toSet() else emptyList()
        return (previous + added).filter(::registers).distinct()
    }

    /** Use the whole branch, including removals before compaction. A branch without a system entry
     * keeps the current loadout. Explicit SDK choices take precedence on initial resume. */
    fun restore(
        branch: List<JsonObject>, extensions: List<ToolAccess>, navigating: Boolean = false
    ): List<String>? {
        if (!navigating && !usesDefaults) return null
        pending.clear()
        restored = emptySet()
        val system = branch.mapNotNull { entry ->
            val message = entry["message"] as? JsonObject
            if (entry.string("type") == "message" && message?.string("role") == "system") Message(message) else null
        }
        if (system.isEmpty()) return null
        val mentioned = system.flatMap { message ->
            (message.fields.objects("toolsAdded") + message.fields.objects("toolsRemoved")).mapNotNull { it.string("name") }
        }.toSet()
        val recorded = Transcript.tools(system).keys.toList()
        val added = extensions.filter { it.name !in mentioned && it.activateOnRegistration }.map { it.name }
        val changes = if (navigating) emptyList() else modifiers
        restored = applyToolModifiers(recorded, changes).toSet()
        pending.addAll(applyToolModifiers(recorded + added, changes).filter(::registers))
        return pending.toList()
    }

    fun refresh(active: List<String>, catalog: List<ToolAccess>, newlyActive: List<String>): List<String> {
        val additions = if (allow == null) newlyActive else catalog.filter {
            declared.allows(it.name) && (it.exposure == Exposure.DIRECT || it.exposure == Exposure.MODEL_ONLY)
        }.map { it.name }
        return (active + additions + pending).distinct()
    }

    fun select(
        catalog: List<ToolAccess>, previous: List<String>, requested: List<String>, userChange: Boolean = true
    ): List<String> {
        val search = catalog.any { it.name == "tool_search" }
        val available = catalog.filter {
            registers(it.name) && it.exposure != Exposure.HIDDEN && activatable(it.name, it.exposure, search)
        }.map { it.name }.toSet()
        val names = requested.filterTo(linkedSetOf()) { it in available }
        val active = previous.filter { it in names } + (names - previous.toSet())
        if (userChange && previous.any { it in restored && it !in active }) pending.clear()
        pending.removeAll(active.toSet())
        return active
    }

    /** Drop names waiting to register after restore or reload. The next agent run records the loadout. */
    fun clearPending() {
        pending.clear()
    }
}
