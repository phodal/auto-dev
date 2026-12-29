@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.prompt

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.coding.resources.Skill
import kotlin.js.json
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

private fun decode(value: dynamic): JsonObject = Json.parseToJsonElement(JSON.stringify(value)).jsonObject
private fun JsonObject.export(): dynamic = JSON.parse<dynamic>(toString())

private fun strings(value: dynamic) = if (value == null) emptyList() else value.unsafeCast<Array<String>>().toList()

private fun <T> record(value: dynamic, convert: (dynamic) -> T): Map<String, T> {
    if (value == null) return emptyMap()
    return js("Object").keys(value).unsafeCast<Array<String>>().associateWith { convert(value[it]) }
}

private fun options(input: dynamic, presentation: dynamic) = BuildSystemPromptOptions(
    cwd = input.cwd,
    selectedTools = strings(input.selectedTools),
    hiddenTools = strings(input.hiddenTools),
    toolSnippets = record(input.toolSnippets) { it as String },
    toolGuidelines = record(input.toolGuidelines, ::strings),
    promptGuidelines = strings(input.promptGuidelines),
    customPrompt = input.customPrompt as? String,
    forceSystemPrompt = input.forceSystemPrompt as? String,
    appendSystemPrompt = input.appendSystemPrompt as? String ?: "",
    contextFiles = List(input.contextFiles?.length as? Int ?: 0) {
        val file = input.contextFiles[it]
        PromptContextFile(file.path, file.content)
    },
    skills = List(input.skills?.length as? Int ?: 0) {
        val skill = input.skills[it]
        Skill(skill.name, skill.description, skill.filePath, skill.baseDir,
            disableModelInvocation = skill.disableModelInvocation == true)
    },
    model = if (input.model == null) null else Model(decode(input.model)),
    sections = record(input.sections) { it as String },
    presentation = if (presentation == null) SystemPromptPresentation() else
        SystemPromptPresentation(presentation.preamble, presentation.toolsNote, presentation.docs),
)

@JsExport
fun jsBuildSystemPrompt(input: dynamic, presentation: dynamic = undefined): String =
    buildSystemPrompt(options(input, presentation))

@JsExport
fun jsBuildSystemPromptSections(input: dynamic, presentation: dynamic = undefined): dynamic =
    buildSystemPromptSections(options(input, presentation)).export()

@JsExport
fun jsBuildSystemPromptState(input: dynamic, presentation: dynamic = undefined): dynamic {
    val state = buildSystemPromptState(options(input, presentation))
    return json("content" to state.content).also { result ->
        state.sections?.let { result["sections"] = it.export() }
    }
}

@JsExport
fun jsDiffSystemPromptSections(previous: dynamic, current: dynamic): dynamic =
    diffSystemPromptSections(decode(previous), decode(current))?.export() ?: undefined
