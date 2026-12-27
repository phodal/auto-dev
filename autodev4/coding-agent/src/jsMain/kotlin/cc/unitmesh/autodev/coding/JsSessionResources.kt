package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.coding.resources.jsExpandPromptTemplate
import cc.unitmesh.autodev.coding.resources.parseSkillCommand
import kotlin.coroutines.cancellation.CancellationException
import kotlin.js.json

internal class JsSessionResources(private val options: dynamic) {
    suspend fun expand(text: String): String {
        if (!text.startsWith('/')) return text
        val loader = options.resourceLoader ?: return text
        val expanded = expandSkill(text, loader)
        if (!expanded.startsWith('/') || loader.getPrompts == null) return expanded
        val prompts = resolve(loader.getPrompts())?.prompts ?: return expanded
        return jsExpandPromptTemplate(expanded, prompts)
    }

    private suspend fun expandSkill(text: String, loader: dynamic): String {
        val command = parseSkillCommand(text) ?: return text
        if (loader.getSkills == null || options.readSkill == null) return text
        val skills = resolve(loader.getSkills())?.skills ?: return text
        val skill = skills.unsafeCast<Array<dynamic>>().firstOrNull { it.name == command.name } ?: return text
        val path = skill.filePath as? String ?: return text
        val baseDir = skill.baseDir as? String ?: return text
        return try {
            val content = resolve(options.readSkill(path)) as? String ?: error("Expected skill file text")
            command.expand(path, baseDir, content)
        } catch (failure: dynamic) {
            if (failure is CancellationException) throw failure
            val runner = options.extensionRunnerRef?.current ?: options.extensionRunner
            if (runner?.emitError != null) {
                runner.emitError(json(
                    "extensionPath" to path, "event" to "skill_expansion",
                    "error" to (failure?.message as? String ?: js("String")(failure) as String)
                ))
            }
            text
        }
    }
}
