package cc.unitmesh.autodev.coding.prompt

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.coding.resources.Skill
import cc.unitmesh.autodev.coding.resources.formatSkillsForPrompt
import kotlinx.serialization.json.*

data class PromptContextFile(val path: String, val content: String)

data class SystemPromptPresentation(
    val preamble: String = "You are AutoDev, a coding assistant. Help the user understand and change their code.",
    val toolsNote: String = "",
    val docs: String = "",
)

/** The host supplies the active loadout, including tools reachable only through other tools. */
data class BuildSystemPromptOptions(
    val cwd: String,
    val selectedTools: List<String> = emptyList(),
    val hiddenTools: List<String> = emptyList(),
    val toolSnippets: Map<String, String> = emptyMap(),
    val toolGuidelines: Map<String, List<String>> = emptyMap(),
    val promptGuidelines: List<String> = emptyList(),
    val customPrompt: String? = null,
    val forceSystemPrompt: String? = null,
    val appendSystemPrompt: String = "",
    val contextFiles: List<PromptContextFile> = emptyList(),
    val skills: List<Skill> = emptyList(),
    val model: Model? = null,
    val sections: Map<String, String> = emptyMap(),
    val presentation: SystemPromptPresentation = SystemPromptPresentation(),
)

private val sectionName = Regex("[a-z][a-z0-9_-]*")
private val readers = listOf("read", "bash")

private fun BuildSystemPromptOptions.rules(tools: List<String>): String {
    val rules = linkedSetOf<String>()
    if (tools.none { it == "grep" || it == "find" || it == "ls" }) {
        val bash = "bash" in tools
        val powershell = "powershell" in tools
        when {
            bash && powershell -> rules.add("Use bash or PowerShell for file operations like listing, searching, and finding files")
            powershell -> rules.add("Use PowerShell for file operations like listing, searching, and finding files")
            bash -> rules.add("Use bash for file operations like ls, rg, find")
        }
    }
    fun add(rule: String) {
        val text = rule.trim()
        if (text.isNotEmpty()) rules.add(text)
    }
    for (tool in tools) toolGuidelines[tool]?.forEach(::add)
    promptGuidelines.forEach(::add)
    add("Be concise in your responses")
    add("Show file paths clearly when working with files")
    return rules.joinToString("\n") { "- $it" }
}

private fun Model.description(): String {
    val name = fields.string("name") ?: id
    val details = if (name == id) "provider: $provider" else "id: $id, provider: $provider"
    return "You are powered by the model $name ($details)."
}

/** Build the replayable sections even when the request has an opaque forced prompt. */
fun buildSystemPromptSections(options: BuildSystemPromptOptions): JsonObject = with(options) {
    val declared = selectedTools.filterNot { it in hiddenTools }
    val parts = linkedMapOf<String, String>()
    if (!customPrompt.isNullOrEmpty()) {
        parts["preamble"] = customPrompt
    } else {
        parts["preamble"] = presentation.preamble
        val snippets = declared.mapNotNull { name ->
            toolSnippets[name]?.takeIf { it.isNotEmpty() }?.let { "- $name: $it" }
        }
        val listing = snippets.joinToString("\n").ifEmpty { "(none)" }
        parts["tools"] = if (presentation.toolsNote.isEmpty()) listing else "$listing\n\n${presentation.toolsNote}"
        parts["rules"] = rules(declared)
        if (presentation.docs.isNotEmpty()) parts["docs"] = presentation.docs
    }
    if (appendSystemPrompt.isNotEmpty()) parts["addendum"] = appendSystemPrompt
    if (contextFiles.isNotEmpty()) {
        parts["project_context"] = contextFiles.joinToString(
            separator = "\n\n", prefix = "Project-specific instructions and guidelines:\n\n",
        ) { "<project_instructions path=\"${it.path}\">\n${it.content}\n</project_instructions>" }
    }
    val reader = readers.firstOrNull { it in declared }
    if (skills.isNotEmpty() && (reader != null || readers.any { it in selectedTools })) {
        val text = formatSkillsForPrompt(skills, reader ?: "indirect").trim()
        if (text.isNotEmpty()) parts["skills"] = text
    }
    model?.let { parts["model"] = it.description() }
    parts["cwd"] = cwd.replace('\\', '/')
    for ((name, text) in sections) {
        require(name != "preamble" && sectionName.matches(name)) { "Invalid system prompt section name: $name" }
        if (text.isNotEmpty()) parts[name] = text
    }
    buildJsonObject {
        for ((name, text) in parts) {
            put(name, if (name == "preamble") text else "<$name>\n$text\n</$name>")
        }
    }
}

data class SystemPromptState(val content: String, val sections: JsonObject? = null)

fun buildSystemPromptState(options: BuildSystemPromptOptions): SystemPromptState =
    options.forceSystemPrompt?.let { SystemPromptState(it) }
        ?: SystemPromptState("", buildSystemPromptSections(options))

fun buildSystemPrompt(options: BuildSystemPromptOptions): String {
    val state = buildSystemPromptState(options)
    return state.sections?.values?.joinToString("\n\n") { it.jsonPrimitive.content } ?: state.content
}

/** Diff against the replayed transcript. A null result skips the update. JSON null removes a section. */
fun diffSystemPromptSections(previous: JsonObject, current: JsonObject): JsonObject? = buildJsonObject {
    for ((name, text) in current) if (previous[name] != text) put(name, text)
    for (name in previous.keys) if (name !in current) put(name, JsonNull)
}.takeIf { it.isNotEmpty() }
