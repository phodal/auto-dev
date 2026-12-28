@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import cc.unitmesh.autodev.coding.resources.jsExpandPromptTemplate
import cc.unitmesh.autodev.coding.resources.parseSkillCommand
import kotlin.coroutines.cancellation.CancellationException
import kotlin.js.Promise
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

private fun missing(value: dynamic): Boolean = value == null || jsTypeOf(value) == "undefined"

private fun items(value: dynamic): List<dynamic> =
    if (missing(value) || value.length == null) emptyList() else List(value.length as Int) { value[it] }

private fun strings(value: dynamic): List<String> =
    items(value).mapNotNull { it as? String }.filter { it.isNotEmpty() }

private fun slash(path: String): String = path.replace('\\', '/')

private fun trimDot(path: String): String {
    val value = slash(path)
    return if (value.startsWith("./")) value.substring(2) else value
}

private fun under(path: String, root: String): Boolean {
    val file = slash(path)
    val base = slash(root).trimEnd('/')
    return file == base || file.startsWith("$base/")
}

private fun relative(path: String, root: String): String {
    val file = slash(path)
    val base = slash(root).trimEnd('/')
    return if (file.startsWith("$base/")) file.substring(base.length + 1) else file
}

private fun glob(pattern: String, value: String): Boolean {
    val source = StringBuilder("^")
    for (char in pattern) when (char) {
        '*' -> source.append(".*")
        '?' -> source.append('.')
        '.', '(', ')', '+', '|', '^', '$', '@', '%', '{', '}', '[', ']', '\\' -> {
            source.append('\\')
            source.append(char)
        }
        else -> source.append(char)
    }
    source.append('$')
    return Regex(source.toString()).matches(value)
}

private fun exactMatch(path: String, pattern: String, baseDir: String): Boolean {
    val target = trimDot(pattern)
    val file = slash(path)
    val rel = relative(path, baseDir)
    if (target == rel || target == file) return true
    if (!file.endsWith("/SKILL.md") && !file.endsWith("SKILL.md")) return false
    val parent = file.substringBeforeLast('/', "")
    return target == relative(parent, baseDir) || target == parent
}

private fun globMatch(path: String, pattern: String, baseDir: String): Boolean {
    val target = trimDot(pattern)
    val file = slash(path)
    val name = file.substringAfterLast('/')
    val rel = relative(path, baseDir)
    if (glob(target, rel) || glob(target, name) || glob(target, file)) return true
    if (!file.endsWith("SKILL.md")) return false
    val parent = file.substringBeforeLast('/', "")
    return glob(target, relative(parent, baseDir)) || glob(target, parent.substringAfterLast('/')) || glob(target, parent)
}

/** Pi override order: ! disables, + restores, - wins last. Auto-discovered files start enabled. */
private fun enabledByOverrides(path: String, patterns: List<String>, baseDir: String): Boolean {
    var enabled = true
    val excludes = patterns.filter { it.startsWith("!") }.map { it.substring(1) }
    val includes = patterns.filter { it.startsWith("+") }.map { it.substring(1) }
    val disables = patterns.filter { it.startsWith("-") }.map { it.substring(1) }
    if (excludes.any { globMatch(path, it, baseDir) }) enabled = false
    if (includes.any { exactMatch(path, it, baseDir) }) enabled = true
    if (disables.any { exactMatch(path, it, baseDir) }) enabled = false
    return enabled
}

private fun plainPaths(entries: List<String>): List<String> =
    entries.filter { entry ->
        val value = entry.trim()
        value.isNotEmpty() && !value.startsWith("!") && !value.startsWith("+") && !value.startsWith("-") &&
            '*' !in value && '?' !in value
    }

/**
 * Loads cwd/agentDir text resources through the host KMP skill and prompt loaders.
 * Never falls back to a real home directory or workspace extension scripts.
 */
@JsExport
class JsSessionResourceLoader(private val options: dynamic, private val host: dynamic) {
    private val cwd = absolute(options.cwd as? String ?: ".")
    private val agentDir = absolute(options.agentDir as? String ?: cwd)
    private val settings = options.settingsManager
    private var skills: dynamic = json("skills" to emptyArray<dynamic>(), "diagnostics" to emptyArray<dynamic>())
    private var prompts: dynamic = json("prompts" to emptyArray<dynamic>(), "diagnostics" to emptyArray<dynamic>())

    fun getSkills(): dynamic = skills

    fun getPrompts(): dynamic = prompts

    fun reload(): Promise<dynamic> = startPromise {
        if (settings?.reload != null) resolve(settings.reload())
        load()
        undefined
    }

    private fun load() {
        require(jsTypeOf(host?.loadSkills) == "function") { "Host must supply loadSkills" }
        require(jsTypeOf(host?.loadPromptTemplates) == "function") { "Host must supply loadPromptTemplates" }
        skills = loadSkills()
        prompts = loadPrompts()
    }

    private fun trusted(): Boolean =
        settings?.isProjectTrusted == null || jsTypeOf(settings.isProjectTrusted) != "function" ||
            settings.isProjectTrusted() == true

    private fun projectDir(): String = resolve(".pi", cwd)

    private fun absolute(path: String): String =
        if (jsTypeOf(host?.resolvePath) == "function") host.resolvePath(path) as String else path

    private fun resolve(path: String, base: String): String {
        if (jsTypeOf(host?.resolvePath) == "function") return host.resolvePath(path, base) as String
        if (path.startsWith("/") || path.startsWith("\\\\")) return path
        return slash(base).trimEnd('/') + "/" + path.trimStart('/', '\\')
    }

    private fun layer(scope: String): dynamic = when {
        settings == null -> null
        scope == "project" && settings.getProjectSettings != null -> settings.getProjectSettings()
        scope != "project" && settings.getGlobalSettings != null -> settings.getGlobalSettings()
        settings.getSettings != null -> settings.getSettings()
        else -> null
    }

    private fun entries(scope: String, key: String): List<String> {
        val snapshot = layer(scope) ?: return emptyList()
        return strings(snapshot[key])
    }

    private fun request(paths: Array<String>, pathKey: String): dynamic = json(
        "cwd" to cwd,
        "agentDir" to agentDir,
        "homeDir" to agentDir,
        "configDir" to ".pi",
        pathKey to paths,
        "includeDefaults" to false,
    )

    private fun settingPaths(scope: String, key: String): List<String> {
        if (scope == "project" && !trusted()) return emptyList()
        val base = if (scope == "project") projectDir() else agentDir
        return plainPaths(entries(scope, key)).map { resolve(it, base) }
    }

    private fun additional(paths: dynamic): List<String> = strings(paths).map { resolve(it, cwd) }

    private fun keep(path: String, key: String, discovered: Boolean): Boolean {
        if (!discovered) return true
        if (!trusted() && under(path, projectDir())) return false
        val project = under(path, projectDir())
        val patterns = entries(if (project) "project" else "user", key)
        val base = if (project) projectDir() else agentDir
        return enabledByOverrides(path, patterns, base)
    }

    private fun applyOverride(base: dynamic, callback: dynamic): dynamic {
        if (jsTypeOf(callback) != "function") return base
        val next = callback(base)
        return if (missing(next)) base else next
    }

    private fun silentMissing(diagnostics: List<dynamic>, root: String?): List<dynamic> {
        if (root == null) return diagnostics
        val target = slash(root)
        return diagnostics.filterNot { item ->
            val path = item.path as? String ?: return@filterNot false
            val message = item.message as? String ?: return@filterNot false
            slash(path) == target && "does not exist" in message
        }
    }

    private fun recoverSkills(loaded: dynamic): List<dynamic> {
        val skills = items(loaded?.skills).toMutableList()
        val seen = skills.mapNotNull { it.filePath as? String }.map { slash(it) }.toMutableSet()
        for (item in items(loaded?.diagnostics)) {
            val loser = item.collision?.loserPath as? String ?: continue
            if (!seen.add(slash(loser))) continue
            val extra = host.loadSkills(request(arrayOf(loser), "skillPaths"))
            skills.addAll(items(extra?.skills))
        }
        return skills
    }

    private fun collideSkills(skills: List<dynamic>, diagnostics: MutableList<dynamic>): List<dynamic> {
        val winners = linkedMapOf<String, dynamic>()
        val seen = linkedSetOf<String>()
        val kept = mutableListOf<dynamic>()
        for (skill in skills) {
            val path = skill.filePath as? String ?: continue
            val name = skill.name as? String ?: continue
            if (!seen.add(slash(path))) continue
            val winner = winners[name]
            if (winner == null) {
                winners[name] = skill
                kept.add(skill)
            } else {
                diagnostics.add(json(
                    "type" to "collision",
                    "message" to "name \"$name\" collision",
                    "path" to path,
                    "collision" to json(
                        "resourceType" to "skill",
                        "name" to name,
                        "winnerPath" to winner.filePath,
                        "loserPath" to path,
                    ),
                ))
            }
        }
        return kept
    }

    private fun collidePrompts(prompts: List<dynamic>, diagnostics: MutableList<dynamic>): List<dynamic> {
        val seen = linkedMapOf<String, dynamic>()
        val kept = mutableListOf<dynamic>()
        for (prompt in prompts) {
            val path = prompt.filePath as? String ?: continue
            val name = prompt.name as? String ?: continue
            val winner = seen[name]
            if (winner == null) {
                seen[name] = prompt
                kept.add(prompt)
            } else {
                diagnostics.add(json(
                    "type" to "collision",
                    "message" to "name \"/$name\" collision",
                    "path" to path,
                    "collision" to json(
                        "resourceType" to "prompt",
                        "name" to name,
                        "winnerPath" to winner.filePath,
                        "loserPath" to path,
                    ),
                ))
            }
        }
        return kept
    }

    private fun loadSkillBatch(
        paths: List<String>,
        discovered: Boolean,
        optionalRoot: String?,
        diagnostics: MutableList<dynamic>,
    ): List<dynamic> {
        if (paths.isEmpty()) return emptyList()
        val loaded = host.loadSkills(request(paths.toTypedArray(), "skillPaths"))
        diagnostics.addAll(silentMissing(items(loaded?.diagnostics).filter { it.collision == null }, optionalRoot))
        return recoverSkills(loaded).filter { skill ->
            val path = skill.filePath as? String ?: return@filter false
            keep(path, "skills", discovered)
        }
    }

    private fun loadPromptBatch(
        paths: List<String>,
        discovered: Boolean,
        diagnostics: MutableList<dynamic>,
    ): List<dynamic> {
        if (paths.isEmpty()) return emptyList()
        val loaded = host.loadPromptTemplates(request(paths.toTypedArray(), "promptPaths"))
        diagnostics.addAll(items(loaded?.diagnostics))
        return items(loaded?.templates ?: loaded?.prompts).filter { prompt ->
            val path = prompt.filePath as? String ?: return@filter false
            keep(path, "prompts", discovered)
        }
    }

    private fun loadSkills(): dynamic {
        val disabled = options.noSkills == true
        val extras = additional(options.additionalSkillPaths)
        val diagnostics = mutableListOf<dynamic>()
        val ordered = mutableListOf<dynamic>()
        if (!disabled) {
            if (trusted()) {
                ordered.addAll(loadSkillBatch(settingPaths("project", "skills"), true, null, diagnostics))
                val root = resolve("skills", projectDir())
                ordered.addAll(loadSkillBatch(listOf(root), true, root, diagnostics))
            }
            ordered.addAll(loadSkillBatch(settingPaths("user", "skills"), true, null, diagnostics))
            val root = resolve("skills", agentDir)
            ordered.addAll(loadSkillBatch(listOf(root), true, root, diagnostics))
        }
        ordered.addAll(loadSkillBatch(extras, false, null, diagnostics))
        val resolved = applyOverride(json(
            "skills" to collideSkills(ordered, diagnostics).toTypedArray(),
            "diagnostics" to diagnostics.toTypedArray(),
        ), options.skillsOverride)
        return json(
            "skills" to (resolved?.skills ?: emptyArray<dynamic>()),
            "diagnostics" to (resolved?.diagnostics ?: emptyArray<dynamic>()),
        )
    }

    private fun loadPrompts(): dynamic {
        val disabled = options.noPromptTemplates == true
        val extras = additional(options.additionalPromptTemplatePaths)
        val diagnostics = mutableListOf<dynamic>()
        val ordered = mutableListOf<dynamic>()
        if (!disabled) {
            if (trusted()) {
                ordered.addAll(loadPromptBatch(settingPaths("project", "prompts"), true, diagnostics))
                ordered.addAll(loadPromptBatch(listOf(resolve("prompts", projectDir())), true, diagnostics))
            }
            ordered.addAll(loadPromptBatch(settingPaths("user", "prompts"), true, diagnostics))
            ordered.addAll(loadPromptBatch(listOf(resolve("prompts", agentDir)), true, diagnostics))
        }
        ordered.addAll(loadPromptBatch(extras, false, diagnostics))
        val resolved = applyOverride(json(
            "prompts" to collidePrompts(ordered, diagnostics).toTypedArray(),
            "diagnostics" to diagnostics.toTypedArray(),
        ), options.promptsOverride)
        return json(
            "prompts" to (resolved?.prompts ?: resolved?.templates ?: emptyArray<dynamic>()),
            "diagnostics" to (resolved?.diagnostics ?: emptyArray<dynamic>()),
        )
    }
}
