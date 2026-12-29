package cc.unitmesh.autodev.coding

import kotlin.js.json

private fun missing(value: dynamic): Boolean = value == null || jsTypeOf(value) == "undefined"

private fun items(value: dynamic): List<dynamic> =
    if (missing(value) || value.length == null) emptyList() else List(value.length as Int) { value[it] }

private fun strings(value: dynamic): List<String> =
    items(value).mapNotNull { it as? String }.filter { it.isNotEmpty() }

private fun keys(value: dynamic): List<String> {
    if (missing(value) || jsTypeOf(value) != "object") return emptyList()
    val names = js("Object.keys")(value)
    return List(names.length as Int) { names[it] as String }
}

private fun textOf(error: dynamic): String =
    error?.message as? String ?: if (error is Throwable) error.message ?: "failed" else "failed"

private val themeFallbacks = mapOf(
    "scrollbarTrack" to "muted",
    "scrollbarThumb" to "text",
    "searchMatchBg" to "selectedBg",
    "searchMatchText" to "text",
    "thinkingMax" to "thinkingXhigh",
)

/**
 * Loads authorized skill, prompt, and theme paths for the JS host.
 * Discovery, trust, and home scanning stay with the caller.
 */
internal class JsResourceAssets(private val options: dynamic, private val host: dynamic) {
    private val cwd = options.cwd as? String ?: error("cwd is required")
    private val agentDir = options.agentDir as? String ?: error("agentDir is required")
    private val fs: dynamic = host.fs
    private val paths: dynamic = host.path

    private var skills: dynamic = emptySkills()
    private var prompts: dynamic = emptyPrompts()
    private var themes: dynamic = emptyThemes()
    private var lastSkillPaths = emptyList<String>()
    private var lastPromptPaths = emptyList<String>()
    private var lastThemePaths = emptyList<String>()
    private var metadataByPath = linkedMapOf<String, dynamic>()
    private var extensionSkills = linkedMapOf<String, dynamic>()
    private var extensionPrompts = linkedMapOf<String, dynamic>()
    private var extensionThemes = linkedMapOf<String, dynamic>()

    fun getSkills(): dynamic = skills
    fun getPrompts(): dynamic = prompts
    fun getThemes(): dynamic = themes

    fun reload(resolved: dynamic, cli: dynamic) {
        requireHost()
        metadataByPath = linkedMapOf()
        extensionSkills = linkedMapOf()
        extensionPrompts = linkedMapOf()
        extensionThemes = linkedMapOf()

        remember(resolved?.skills)
        remember(resolved?.prompts)
        remember(resolved?.themes)
        rememberCli(cli?.skills)
        rememberCli(cli?.prompts)
        rememberCli(cli?.themes)

        val skillPaths = if (options.noSkills == true) {
            mergePaths(enabled(cli?.skills), strings(options.additionalSkillPaths))
        } else {
            mergePaths(enabled(cli?.skills) + enabledSkills(resolved?.skills), strings(options.additionalSkillPaths))
        }
        lastSkillPaths = skillPaths
        updateSkills(skillPaths)
        missingAdditional(options.additionalSkillPaths, "Skill path does not exist", "skills", localOnly = true)

        val promptPaths = if (options.noPromptTemplates == true) {
            mergePaths(enabled(cli?.prompts), strings(options.additionalPromptTemplatePaths))
        } else {
            mergePaths(enabled(cli?.prompts) + enabled(resolved?.prompts), strings(options.additionalPromptTemplatePaths))
        }
        lastPromptPaths = promptPaths
        updatePrompts(promptPaths)
        missingAdditional(
            options.additionalPromptTemplatePaths, "Prompt template path does not exist",
            "prompts", localOnly = true,
        )

        val themePaths = if (options.noThemes == true) {
            mergePaths(enabled(cli?.themes), strings(options.additionalThemePaths))
        } else {
            mergePaths(enabled(cli?.themes) + enabled(resolved?.themes), strings(options.additionalThemePaths))
        }
        lastThemePaths = themePaths
        updateThemes(themePaths)
        missingAdditional(options.additionalThemePaths, "Theme path does not exist", "themes", localOnly = false)
    }

    fun extendResources(paths: dynamic) {
        requireHost()
        val skillEntries = normalizeExtension(paths?.skillPaths)
        val promptEntries = normalizeExtension(paths?.promptPaths)
        val themeEntries = normalizeExtension(paths?.themePaths)
        for (entry in skillEntries) extensionSkills[entry.first] = sourceInfo(entry.first, entry.second)
        for (entry in promptEntries) extensionPrompts[entry.first] = sourceInfo(entry.first, entry.second)
        for (entry in themeEntries) extensionThemes[entry.first] = sourceInfo(entry.first, entry.second)
        if (skillEntries.isNotEmpty()) {
            lastSkillPaths = mergePaths(lastSkillPaths, skillEntries.map { it.first })
            updateSkills(lastSkillPaths)
        }
        if (promptEntries.isNotEmpty()) {
            lastPromptPaths = mergePaths(lastPromptPaths, promptEntries.map { it.first })
            updatePrompts(lastPromptPaths)
        }
        if (themeEntries.isNotEmpty()) {
            lastThemePaths = mergePaths(lastThemePaths, themeEntries.map { it.first })
            updateThemes(lastThemePaths)
        }
    }

    private fun requireHost() {
        require(!missing(fs)) { "Host must supply fs" }
        require(!missing(paths)) { "Host must supply path" }
        require(jsTypeOf(host?.resolvePath) == "function") { "Host must supply resolvePath" }
        require(jsTypeOf(host?.loadSkills) == "function") { "Host must supply loadSkills" }
        require(jsTypeOf(host?.loadPromptTemplates) == "function") { "Host must supply loadPromptTemplates" }
    }

    private fun emptySkills() = json("skills" to emptyArray<dynamic>(), "diagnostics" to emptyArray<dynamic>())
    private fun emptyPrompts() = json("prompts" to emptyArray<dynamic>(), "diagnostics" to emptyArray<dynamic>())
    private fun emptyThemes() = json("themes" to emptyArray<dynamic>(), "diagnostics" to emptyArray<dynamic>())

    private fun remember(resources: dynamic) {
        for (resource in items(resources)) {
            val path = resource.path as? String ?: continue
            if (path !in metadataByPath) metadataByPath[path] = resource.metadata
        }
    }

    private fun rememberCli(resources: dynamic) {
        for (resource in items(resources)) {
            val path = resource.path as? String ?: continue
            if (path !in metadataByPath) {
                metadataByPath[path] = json("source" to "cli", "scope" to "temporary", "origin" to "top-level")
            }
        }
    }

    private fun enabled(resources: dynamic): List<String> =
        items(resources).mapNotNull { resource ->
            if (resource.enabled == true) resource.path as? String else null
        }

    private fun enabledSkills(resources: dynamic): List<String> =
        items(resources).mapNotNull { resource ->
            if (resource.enabled != true) return@mapNotNull null
            mapSkillPath(resource)
        }

    private fun mapSkillPath(resource: dynamic): String {
        val path = resource.path as String
        val metadata = resource.metadata
        if (metadata?.source != "auto" && metadata?.origin != "package") return path
        val directory = try {
            fs.statSync(path).isDirectory() as Boolean
        } catch (_: dynamic) {
            return path
        }
        if (!directory) return path
        val skillFile = paths.join(path, "SKILL.md") as String
        if (exists(skillFile)) {
            if (skillFile !in metadataByPath) metadataByPath[skillFile] = metadata
            return skillFile
        }
        return path
    }

    private fun updateSkills(skillPaths: List<String>) {
        val loaded = if (options.noSkills == true && skillPaths.isEmpty()) {
            emptySkills()
        } else {
            callLoader(host.loadSkills, json(
                "cwd" to cwd, "agentDir" to agentDir, "homeDir" to agentDir, "configDir" to ".pi",
                "skillPaths" to skillPaths.toTypedArray(), "includeDefaults" to false,
            ))
        }
        val overridden = applyOverride(options.skillsOverride, json(
            "skills" to (loaded?.skills ?: emptyArray<dynamic>()),
            "diagnostics" to (loaded?.diagnostics ?: emptyArray<dynamic>()),
        ))
        val next = items(overridden?.skills).map { skill ->
            val filePath = skill.filePath as? String ?: ""
            skill.sourceInfo = findSourceInfo(filePath, extensionSkills) ?: skill.sourceInfo ?: defaultSourceInfo(filePath)
            skill
        }
        skills = json(
            "skills" to next.toTypedArray(),
            "diagnostics" to items(overridden?.diagnostics).toTypedArray(),
        )
    }

    private fun updatePrompts(promptPaths: List<String>) {
        val loaded = if (options.noPromptTemplates == true && promptPaths.isEmpty()) {
            json("templates" to emptyArray<dynamic>(), "diagnostics" to emptyArray<dynamic>())
        } else {
            callLoader(host.loadPromptTemplates, json(
                "cwd" to cwd, "agentDir" to agentDir, "homeDir" to agentDir, "configDir" to ".pi",
                "promptPaths" to promptPaths.toTypedArray(), "includeDefaults" to false,
            ))
        }
        val deduped = dedupePrompts(items(loaded?.templates ?: loaded?.prompts))
        val diagnostics = items(loaded?.diagnostics) + deduped.second
        val overridden = applyOverride(options.promptsOverride, json(
            "prompts" to deduped.first.toTypedArray(),
            "diagnostics" to diagnostics.toTypedArray(),
        ))
        val next = items(overridden?.prompts ?: overridden?.templates).map { prompt ->
            val filePath = prompt.filePath as? String ?: ""
            prompt.sourceInfo = findSourceInfo(filePath, extensionPrompts) ?: prompt.sourceInfo ?: defaultSourceInfo(filePath)
            prompt
        }
        prompts = json(
            "prompts" to next.toTypedArray(),
            "diagnostics" to items(overridden?.diagnostics).toTypedArray(),
        )
    }

    private fun updateThemes(themePaths: List<String>) {
        val loaded = if (options.noThemes == true && themePaths.isEmpty()) {
            emptyThemes()
        } else {
            loadThemes(themePaths)
        }
        val deduped = dedupeThemes(items(loaded.themes))
        val diagnostics = items(loaded.diagnostics) + deduped.second
        val overridden = applyOverride(options.themesOverride, json(
            "themes" to deduped.first.toTypedArray(),
            "diagnostics" to diagnostics.toTypedArray(),
        ))
        val next = items(overridden?.themes).map { theme ->
            val sourcePath = theme.sourcePath as? String
            if (sourcePath != null) {
                theme.sourceInfo = findSourceInfo(sourcePath, extensionThemes) ?: theme.sourceInfo ?: defaultSourceInfo(sourcePath)
            }
            theme
        }
        themes = json(
            "themes" to next.toTypedArray(),
            "diagnostics" to items(overridden?.diagnostics).toTypedArray(),
        )
    }

    private fun applyOverride(override: dynamic, base: dynamic): dynamic =
        if (jsTypeOf(override) == "function") override(base) else base

    private fun callLoader(fn: dynamic, request: dynamic): dynamic {
        val arity = (fn.length as? Number)?.toInt() ?: 0
        return if (arity >= 2) fn(request, host) else fn(request)
    }

    private fun missingAdditional(raw: dynamic, message: String, kind: String, localOnly: Boolean) {
        val target = when (kind) {
            "skills" -> skills
            "prompts" -> prompts
            else -> themes
        }
        val current = items(target.diagnostics).toMutableList()
        var changed = false
        for (path in strings(raw)) {
            if (localOnly && !isLocalPath(path)) continue
            val resolved = resolveResourcePath(path)
            if (exists(resolved)) continue
            if (current.any { it.path == resolved }) continue
            current.add(json("type" to "error", "message" to message, "path" to resolved))
            changed = true
        }
        if (changed) target.diagnostics = current.toTypedArray()
    }

    private fun normalizeExtension(entries: dynamic): List<Pair<String, dynamic>> =
        items(entries).mapNotNull { entry ->
            val path = entry.path as? String ?: return@mapNotNull null
            val metadata = entry.metadata ?: json()
            val resolvedMeta = if (!missing(metadata.baseDir)) {
                json(
                    "source" to metadata.source, "scope" to metadata.scope, "origin" to metadata.origin,
                    "baseDir" to resolveResourcePath(metadata.baseDir as String),
                ).also { if (!missing(metadata.changelogPath)) it["changelogPath"] = metadata.changelogPath }
            } else metadata
            resolveResourcePath(path) to resolvedMeta
        }

    private fun mergePaths(primary: List<String>, additional: List<String>): List<String> {
        val merged = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        for (path in primary + additional) {
            val resolved = resolveResourcePath(path)
            val key = pathKey(resolved)
            if (!seen.add(key)) continue
            merged.add(resolved)
        }
        return merged
    }

    private fun resolveResourcePath(path: String): String {
        if (isSynthetic(path)) return path
        val trimmed = path.trim()
        val local = if (trimmed.startsWith("file://") && jsTypeOf(host.fileURLToPath) == "function") {
            host.fileURLToPath(trimmed) as String
        } else path
        return host.resolvePath(local, cwd, json("trim" to true, "homeDir" to agentDir)) as String
    }

    private fun pathKey(path: String): String {
        if (isSynthetic(path)) return path
        val real = try {
            fs.realpathSync(path) as String
        } catch (_: dynamic) {
            path
        }
        val resolved = paths.resolve(real) as String
        return if (windows()) resolved.lowercase() else resolved
    }

    private fun windows(): Boolean {
        val platform = host.platform
        return platform == "win32" || (jsTypeOf(platform) == "function" && platform() == "win32")
    }

    private fun exists(path: String): Boolean = try {
        fs.existsSync(path) as Boolean
    } catch (_: dynamic) {
        false
    }

    private fun isSynthetic(path: String): Boolean =
        path.startsWith("builtin:") || (path.startsWith("<") && path.endsWith(">"))

    private fun isLocalPath(value: String): Boolean {
        val trimmed = value.trim()
        return listOf("npm:", "git:", "github:", "http:", "https:", "ssh:", "builtin:").none { trimmed.startsWith(it) }
    }

    private fun findSourceInfo(resourcePath: String, extra: Map<String, dynamic>): dynamic {
        if (resourcePath.isEmpty()) return null
        if (isSynthetic(resourcePath)) return defaultSourceInfo(resourcePath)
        val normalized = paths.resolve(resourcePath) as String
        for ((sourcePath, info) in extra) {
            if (within(sourcePath, normalized)) {
                return copyInfo(info, resourcePath)
            }
        }
        val match = metadataByPath[normalized] ?: metadataByPath[resourcePath]
        if (match != null) return sourceInfo(resourcePath, match)
        for ((sourcePath, metadata) in metadataByPath) {
            if (within(sourcePath, normalized)) return sourceInfo(resourcePath, metadata)
        }
        return null
    }

    private fun defaultSourceInfo(filePath: String): dynamic {
        if (filePath.startsWith("builtin:")) {
            return json("path" to filePath, "source" to "builtin", "scope" to "temporary", "origin" to "top-level")
        }
        if (filePath.startsWith("<") && filePath.endsWith(">")) {
            val source = filePath.substring(1, filePath.length - 1).substringBefore(':').ifEmpty { "temporary" }
            return json("path" to filePath, "source" to source, "scope" to "temporary", "origin" to "top-level")
        }
        val normalized = paths.resolve(filePath) as String
        val agentRoots = listOf("skills", "prompts", "themes", "extensions").map { paths.join(agentDir, it) as String }
        val projectRoots = listOf("skills", "prompts", "themes", "extensions").map {
            paths.join(cwd, ".pi", it) as String
        }
        for (root in agentRoots) {
            if (under(normalized, root)) {
                return json(
                    "path" to filePath, "source" to "local", "scope" to "user",
                    "origin" to "top-level", "baseDir" to root,
                )
            }
        }
        for (root in projectRoots) {
            if (under(normalized, root)) {
                return json(
                    "path" to filePath, "source" to "local", "scope" to "project",
                    "origin" to "top-level", "baseDir" to root,
                )
            }
        }
        val directory = try {
            fs.statSync(normalized).isDirectory() as Boolean
        } catch (_: dynamic) {
            false
        }
        val baseDir = if (directory) normalized else paths.resolve(normalized, "..") as String
        return json(
            "path" to filePath, "source" to "local", "scope" to "temporary",
            "origin" to "top-level", "baseDir" to baseDir,
        )
    }

    private fun sourceInfo(path: String, metadata: dynamic): dynamic = json(
        "path" to path,
        "source" to (metadata?.source ?: "local"),
        "scope" to (metadata?.scope ?: "temporary"),
        "origin" to (metadata?.origin ?: "top-level"),
        "baseDir" to (metadata?.baseDir ?: undefined),
    ).also { if (!missing(metadata?.changelogPath)) it["changelogPath"] = metadata.changelogPath }

    private fun copyInfo(info: dynamic, path: String): dynamic = json(
        "path" to path,
        "source" to info.source,
        "scope" to info.scope,
        "origin" to info.origin,
        "baseDir" to (info.baseDir ?: undefined),
    ).also { if (!missing(info.changelogPath)) it["changelogPath"] = info.changelogPath }

    private fun under(target: String, root: String): Boolean {
        val normalizedRoot = paths.resolve(root) as String
        if (target == normalizedRoot) return true
        val sep = paths.sep as String
        val prefix = if (normalizedRoot.endsWith(sep)) normalizedRoot else normalizedRoot + sep
        return target.startsWith(prefix)
    }

    private fun within(parent: String, child: String): Boolean {
        val parentKey = comparisonKey(parent)
        val childKey = comparisonKey(child)
        if (childKey == parentKey) return true
        val sep = paths.sep as String
        return childKey.startsWith(if (parentKey.endsWith(sep)) parentKey else parentKey + sep)
    }

    private fun comparisonKey(path: String): String {
        val resolved = paths.resolve(path) as String
        return if (windows()) resolved.lowercase() else resolved
    }

    private fun dedupePrompts(loaded: List<dynamic>): Pair<List<dynamic>, List<dynamic>> {
        val seen = linkedMapOf<String, dynamic>()
        val diagnostics = mutableListOf<dynamic>()
        for (prompt in loaded) {
            val name = prompt.name as? String ?: continue
            val existing = seen[name]
            if (existing != null) {
                diagnostics.add(json(
                    "type" to "collision",
                    "message" to "name \"/$name\" collision",
                    "path" to prompt.filePath,
                    "collision" to json(
                        "resourceType" to "prompt", "name" to name,
                        "winnerPath" to existing.filePath, "loserPath" to prompt.filePath,
                    ),
                ))
            } else {
                seen[name] = prompt
            }
        }
        return seen.values.toList() to diagnostics
    }

    private fun loadThemes(themePaths: List<String>): dynamic {
        val loaded = mutableListOf<dynamic>()
        val diagnostics = mutableListOf<dynamic>()
        for (path in themePaths) {
            val resolved = resolveResourcePath(path)
            if (!exists(resolved)) {
                diagnostics.add(json("type" to "warning", "message" to "theme path does not exist", "path" to resolved))
                continue
            }
            try {
                val stat = fs.statSync(resolved)
                when {
                    stat.isDirectory() as Boolean -> loadThemesFromDir(resolved, loaded, diagnostics)
                    stat.isFile() as Boolean && resolved.endsWith(".json") ->
                        loadThemeFromFile(resolved, loaded, diagnostics)
                    else -> diagnostics.add(json(
                        "type" to "warning", "message" to "theme path is not a json file", "path" to resolved,
                    ))
                }
            } catch (error: dynamic) {
                diagnostics.add(json("type" to "warning", "message" to textOf(error), "path" to resolved))
            }
        }
        return json("themes" to loaded.toTypedArray(), "diagnostics" to diagnostics.toTypedArray())
    }

    private fun loadThemesFromDir(dir: String, themes: MutableList<dynamic>, diagnostics: MutableList<dynamic>) {
        if (!exists(dir)) return
        try {
            val entries = fs.readdirSync(dir, json("withFileTypes" to true))
            for (entry in items(entries)) {
                val name = entry.name as? String ?: continue
                var isFile = entry.isFile() as Boolean
                if (entry.isSymbolicLink() as Boolean) {
                    try {
                        isFile = fs.statSync(paths.join(dir, name)).isFile() as Boolean
                    } catch (_: dynamic) {
                        continue
                    }
                }
                if (!isFile || !name.endsWith(".json")) continue
                loadThemeFromFile(paths.join(dir, name) as String, themes, diagnostics)
            }
        } catch (error: dynamic) {
            diagnostics.add(json("type" to "warning", "message" to textOf(error), "path" to dir))
        }
    }

    private fun loadThemeFromFile(filePath: String, themes: MutableList<dynamic>, diagnostics: MutableList<dynamic>) {
        try {
            themes.add(readTheme(filePath))
        } catch (error: dynamic) {
            diagnostics.add(json("type" to "warning", "message" to textOf(error), "path" to filePath))
        }
    }

    private fun readTheme(filePath: String): dynamic {
        val raw = fs.readFileSync(filePath, "utf8") as String
        val content = if (raw.startsWith("\uFEFF")) raw.substring(1) else raw
        val parsed = try {
            JSON.parse<dynamic>(content)
        } catch (error: dynamic) {
            throw IllegalArgumentException("Failed to parse theme $filePath: ${textOf(error)}")
        }
        if (parsed == null || jsTypeOf(parsed) != "object" || missing(parsed.colors)) {
            throw IllegalArgumentException("Invalid theme \"$filePath\": expected an object with a \"colors\" map.")
        }
        val colors = resolveThemeColors(parsed.colors, parsed.vars)
        return json(
            "name" to (parsed.name ?: undefined),
            "sourcePath" to filePath,
            "colors" to colors,
            "appearance" to (parsed.appearance ?: undefined),
        )
    }

    private fun resolveThemeColors(colors: dynamic, vars: dynamic): dynamic {
        val resolved = json()
        for (name in keys(colors)) {
            resolved[name] = resolveVar(colors[name], vars, mutableSetOf())
        }
        for ((token, fallback) in themeFallbacks) {
            if (!missing(resolved[token])) continue
            val value = resolved[fallback]
            if (missing(value)) {
                throw IllegalArgumentException("Theme token $token has unresolved fallback $fallback")
            }
            resolved[token] = value
        }
        return resolved
    }

    private fun resolveVar(value: dynamic, vars: dynamic, visited: MutableSet<String>): dynamic {
        if (jsTypeOf(value) == "number") return value
        val text = value as? String ?: throw IllegalArgumentException("Invalid theme color value")
        if (text.isEmpty() || text.startsWith("#") || text.startsWith("oklch(", ignoreCase = true) ||
            text.startsWith("okhsl(", ignoreCase = true)
        ) {
            return text
        }
        if (!visited.add(text)) throw IllegalArgumentException("Circular variable reference detected: $text")
        if (missing(vars) || missing(vars[text])) throw IllegalArgumentException("Variable reference not found: $text")
        return resolveVar(vars[text], vars, visited)
    }

    private fun dedupeThemes(loaded: List<dynamic>): Pair<List<dynamic>, List<dynamic>> {
        val seen = linkedMapOf<String, dynamic>()
        val diagnostics = mutableListOf<dynamic>()
        for (theme in loaded) {
            val name = theme.name as? String ?: "unnamed"
            val existing = seen[name]
            if (existing != null) {
                diagnostics.add(json(
                    "type" to "collision",
                    "message" to "name \"$name\" collision",
                    "path" to theme.sourcePath,
                    "collision" to json(
                        "resourceType" to "theme", "name" to name,
                        "winnerPath" to (existing.sourcePath ?: "<builtin>"),
                        "loserPath" to (theme.sourcePath ?: "<builtin>"),
                    ),
                ))
            } else {
                seen[name] = theme
            }
        }
        return seen.values.toList() to diagnostics
    }
}
