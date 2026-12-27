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

    // A non-MCP SDK allowlist leaves MCP tools available to tool search and codemode.
    private val mcpResources = listOf("list_mcp_resources", "list_mcp_resource_templates", "read_mcp_resource")
    private val registry = allow?.let { names ->
        if (names.isEmpty() || names.any { it.startsWith("mcp__") }) names
        else names + "mcp__*" + mcpResources
    }

    // The embedding host may also supply a registration ceiling. Never expand that grant.
    val allowed = when {
        allow?.isEmpty() == true -> emptyList()
        allowedToolNames == null -> registry
        explicit == null && noTools != "all" -> allowedToolNames
        allowedToolNames.none { '*' in it } -> allowedToolNames.filter(ToolSelection(registry)::allows)
        allow != null && allow.none { '*' in it } -> allow.filter(ToolSelection(allowedToolNames)::allows)
        else -> allowedToolNames
    }
    private val registered = ToolSelection(allowed, excluded)
    private val pending = linkedSetOf<String>()
    private var restored = emptySet<String>()

    private fun defaults(settings: List<String>?) =
        applyToolModifiers(if (noTools != null) emptyList() else settings ?: defaultToolNames, modifiers)

    // Expand patterns against declarable tools in refresh, never against deferred registrations.
    fun startup(settings: List<String>?): List<String> =
        (initial ?: allow ?: defaults(settings)).filter { '*' !in it && registered.allows(it) }

    fun reload(previous: List<String>, before: List<String>?, after: List<String>?): List<String> {
        pending.addAll(previous)
        restored = previous.toSet()
        val added = if (usesDefaults) defaults(after) - defaults(before).toSet() else emptyList()
        return (previous + added).filter { registered.allows(it) }.distinct()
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
            (message.fields.objects("toolsAdded") + message.fields.objects("toolsRemoved")).map { it.string("name") }
        }.toSet()
        val recorded = Transcript.tools(system).keys.toList()
        val added = extensions.filter { it.name !in mentioned && it.activateOnRegistration }.map { it.name }
        val changes = if (navigating) emptyList() else modifiers
        restored = applyToolModifiers(recorded, changes).toSet()
        pending.addAll(applyToolModifiers(recorded + added, changes).filter { registered.allows(it) })
        return pending.toList()
    }

    fun refresh(active: List<String>, catalog: List<ToolAccess>, newlyActive: List<String>): List<String> {
        val additions = if (allow == null) newlyActive else catalog.filter {
            declared.allows(it.name) && (it.exposure == Exposure.DIRECT || it.exposure == Exposure.MODEL_ONLY)
        }.map { it.name }
        return (active + additions + pending).distinct()
    }

    fun select(catalog: List<ToolAccess>, previous: List<String>, requested: List<String>): List<String> {
        val searchable = catalog.any { it.name == "tool_search" && registered.allows(it.name) }
        val eligible = catalog.filter {
            declared.allows(it.name) || (searchable && it.exposure != Exposure.DIRECT &&
                (it.name.startsWith("mcp__") || it.name in mcpResources))
        }
        val active = registered.select(eligible, previous, requested)
        if (previous.any { it in restored && it !in active }) pending.clear()
        pending.removeAll(active.toSet())
        return active
    }
}
