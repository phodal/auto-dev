package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import kotlin.js.Promise
import kotlin.js.json

private const val CONFIG_DIR = ".pi"
private val npmName = Regex("""((?:@[a-zA-Z0-9_-][a-zA-Z0-9_.-]*/)?[a-zA-Z0-9_-][a-zA-Z0-9_.-]*)(?:@([a-zA-Z0-9._+-]+))?""")
private const val BUILTIN_PREFIX = "builtin:"
private val RESOURCE_TYPES = listOf("extensions", "skills", "prompts", "themes")
private val REMOTE_PREFIXES = listOf("npm:", "git:", "github:", "http:", "https:", "ssh:")
private val IGNORE_NAMES = listOf(".gitignore", ".ignore", ".fdignore")

private fun missing(value: dynamic): Boolean = value == null || jsTypeOf(value) == "undefined"

private fun isArray(value: dynamic): Boolean = js("Array").isArray(value) == true

private fun items(value: dynamic): List<dynamic> =
    if (missing(value) || value.length == null) emptyList() else List(value.length as Int) { value[it] }

private fun strings(value: dynamic): List<String> =
    items(value).mapNotNull { it as? String }

private fun posix(path: String, separator: String): String =
    if (separator == "/") path else path.replace(separator, "/")

private fun overridePattern(value: String): Boolean =
    value.startsWith("!") || value.startsWith("+") || value.startsWith("-")

private fun globPattern(value: String): Boolean = '*' in value || '?' in value

private fun localSource(value: String): Boolean {
    val trimmed = value.trim()
    if (trimmed.startsWith(BUILTIN_PREFIX)) return false
    val lower = trimmed.lowercase()
    return REMOTE_PREFIXES.none { lower.startsWith(it) } && !trimmed.startsWith("git@")
}

private fun globMatch(value: String, pattern: String): Boolean {
    val source = StringBuilder("^")
    var index = 0
    while (index < pattern.length) {
        val char = pattern[index]
        when {
            char == '*' && index + 1 < pattern.length && pattern[index + 1] == '*' -> {
                source.append(".*")
                index += 2
                if (index < pattern.length && pattern[index] == '/') index += 1
            }
            char == '*' -> {
                source.append("[^/]*")
                index += 1
            }
            char == '?' -> {
                source.append("[^/]")
                index += 1
            }
            char == '.' || char == '(' || char == ')' || char == '+' || char == '|' ||
                char == '^' || char == '$' || char == '@' || char == '%' || char == '{' ||
                char == '}' || char == '[' || char == ']' || char == '\\' -> {
                source.append('\\').append(char)
                index += 1
            }
            else -> {
                source.append(char)
                index += 1
            }
        }
    }
    source.append('$')
    return Regex(source.toString()).matches(value)
}

private class IgnoreRule(val negated: Boolean, val dirOnly: Boolean, val regex: Regex)

private class IgnoreSet {
    private val rules = mutableListOf<IgnoreRule>()

    fun add(lines: List<String>, prefix: String) {
        for (raw in lines) {
            var line = raw
            if (line.endsWith("\r")) line = line.dropLast(1)
            val trimmed = line.trim()
            if (trimmed.isEmpty() || (trimmed.startsWith("#") && !trimmed.startsWith("\\#"))) continue
            var pattern = line.trimEnd()
            var negated = false
            if (pattern.startsWith("!")) {
                negated = true
                pattern = pattern.substring(1)
            } else if (pattern.startsWith("\\!")) {
                pattern = pattern.substring(1)
            }
            var dirOnly = false
            if (pattern.endsWith("/")) {
                dirOnly = true
                pattern = pattern.dropLast(1)
            }
            var anchored = false
            if (pattern.startsWith("/")) {
                anchored = true
                pattern = pattern.substring(1)
            }
            if (pattern.isEmpty()) continue
            val body = globToIgnore(pattern)
            val prefixed = if (prefix.isEmpty()) body else globToIgnore(prefix) + body
            val regex = when {
                anchored || prefix.isNotEmpty() || '/' in pattern -> Regex("^$prefixed(?:/.*)?$")
                else -> Regex("(?:^|/)$prefixed(?:/.*)?$")
            }
            rules.add(IgnoreRule(negated, dirOnly, regex))
        }
    }

    fun ignores(relative: String, directory: Boolean): Boolean {
        val path = relative.trimEnd('/')
        if (path.isEmpty()) return false
        var ignored = false
        for (rule in rules) {
            if (rule.dirOnly && !directory && !rule.regex.matches(path)) continue
            if (rule.regex.matches(path) || rule.regex.matches("$path/")) ignored = !rule.negated
        }
        return ignored
    }
}

private fun globToIgnore(pattern: String): String {
    val source = StringBuilder()
    var index = 0
    while (index < pattern.length) {
        val char = pattern[index]
        when {
            char == '*' && index + 1 < pattern.length && pattern[index + 1] == '*' -> {
                source.append(".*")
                index += 2
                if (index < pattern.length && pattern[index] == '/') index += 1
            }
            char == '*' -> {
                source.append("[^/]*")
                index += 1
            }
            char == '?' -> {
                source.append("[^/]")
                index += 1
            }
            char == '.' || char == '(' || char == ')' || char == '+' || char == '|' ||
                char == '^' || char == '$' || char == '@' || char == '%' || char == '{' ||
                char == '}' || char == '[' || char == ']' || char == '\\' -> {
                source.append('\\').append(char)
                index += 1
            }
            else -> {
                source.append(char)
                index += 1
            }
        }
    }
    return source.toString()
}

private class Resolved(
    val path: String,
    val enabled: Boolean,
    val source: String,
    val scope: String,
    val origin: String,
    val baseDir: String?,
    val changelogPath: String?,
    val packageRoot: String?,
)

/**
 * Trusted local ResolvedPaths for Node. Remote installs stay unsupported.
 * Project files and settings are read only when isProjectTrusted() is true.
 */
internal class JsLocalPackagePaths(private val options: dynamic, private val host: dynamic) {
    private val discovery = JsExtensionDiscovery(host)
    private val cwd = absolute(text(options?.cwd) ?: error("cwd is required"))
    private val agentDir = absolute(text(options?.agentDir) ?: error("agentDir is required"))
    private val settings = options?.settingsManager
    private val builtins = strings(options?.builtinExtensions)

    fun resolve(): Promise<dynamic> = startPromise {
        val trusted = projectTrusted()
        val global = settingsLayer("global")
        val project = if (trusted) settingsLayer("project") else null
        val packages = mutableListOf<Pair<dynamic, String>>()
        if (trusted) for (pkg in items(project?.packages)) packages.add(Pair(pkg, "project"))
        for (pkg in items(global?.packages)) packages.add(Pair(pkg, "user"))
        val selected = dedupePackages(packages)
        val found = linkedMapOf<String, MutableList<Resolved>>()
        for (type in RESOURCE_TYPES) found[type] = mutableListOf()
        val failures = mutableListOf<dynamic>()
        resolvePackages(selected, found, failures)

        val projectBase = discovery.join(cwd, CONFIG_DIR)
        for (type in RESOURCE_TYPES) {
            if (trusted) {
                localEntries(strings(if (project == null) null else project[type]), type, found, "local", "project", projectBase)
            }
            localEntries(strings(if (global == null) null else global[type]), type, found, "local", "user", agentDir)
        }
        autoDiscover(found, global, project, trusted, projectBase)
        for (name in builtins) {
            val path = BUILTIN_PREFIX + name
            val projectEnabled = if (trusted) {
                autoloadState(path, strings(project?.extensions), projectBase)
            } else null
            add(
                found, "extensions", path, "builtin",
                if (projectEnabled == null) "user" else "project", "top-level",
                projectEnabled ?: enabledByOverrides(path, strings(global?.extensions), agentDir),
                null, null, null,
            )
        }
        export(found, failures)
    }

    fun resolveExtensionSources(sources: dynamic, flags: dynamic): Promise<dynamic> = startPromise {
        val scope = when {
            flags?.temporary == true -> "temporary"
            flags?.local == true -> "project"
            else -> "user"
        }
        if (scope == "project" && !projectTrusted()) {
            error("Project is not trusted; refusing to access project package storage")
        }
        val found = linkedMapOf<String, MutableList<Resolved>>()
        for (type in RESOURCE_TYPES) found[type] = mutableListOf()
        val failures = mutableListOf<dynamic>()
        val listed = strings(sources)
        for (source in listed.filter { it.startsWith(BUILTIN_PREFIX) }) {
            add(found, "extensions", source, "builtin", scope, "top-level", true, null, null, null)
        }
        val packages = listed.filter { !it.startsWith(BUILTIN_PREFIX) }.map { it to scope }
        resolvePackages(packages, found, failures)
        export(found, failures)
    }

    private suspend fun resolvePackages(
        sources: List<Pair<dynamic, String>>,
        found: MutableMap<String, MutableList<Resolved>>,
        failures: MutableList<dynamic>,
    ) {
        for ((pkg, scope) in sources) {
            val source = packageSource(pkg)
            val delta = autoloadDelta(pkg, scope, sources)
            val resolvedSource = delta?.first ?: source
            val resolvedScope = delta?.second ?: scope
            val baseDir = baseDirFor(resolvedScope)
            val location = when {
                localSource(resolvedSource) -> resolvedSource
                else -> {
                    val cached = cachedNpmPackage(resolvedSource, resolvedScope, baseDir)
                    cached ?: requestPackage(resolvedSource, resolvedScope, failures) ?: continue
                }
            }
            resolveLocalPackage(location, pkg, found, source, scope, baseDir)
        }
    }

    // Only consume packages already materialized in this scope. Never interpret npm
    // ranges, dist tags or file specifiers as filesystem paths.
    private fun cachedNpmPackage(source: String, scope: String, base: String): String? {
        if (scope == "temporary" || !source.startsWith("npm:")) return null
        val match = npmName.matchEntire(source.removePrefix("npm:")) ?: return null
        val (name, version) = match.destructured
        val root = discovery.join(discovery.join(base, "npm", "node_modules"), name)
        val manifest = discovery.join(root, "package.json")
        if (!discovery.isFile(manifest)) return null
        val metadata = js("JSON").parse(discovery.read(manifest))
        if (metadata.name != name || (version.isNotEmpty() && metadata.version != version)) return null
        return root
    }

    private suspend fun requestPackage(source: String, scope: String, failures: MutableList<dynamic>): String? {
        var message = "unsupported remote package source"
        if (jsTypeOf(host.installPackage) == "function") {
            try {
                val root = resolve(host.installPackage(json("source" to source, "scope" to scope)))
                require(root is String && host.path.isAbsolute(root) == true && discovery.isDirectory(root)) {
                    "Package host must supply an installed directory"
                }
                return root
            } catch (e: dynamic) {
                message = e?.message as? String ?: "package installation failed"
            }
        }
        failures.add(json("source" to source, "scope" to scope, "message" to message))
        return null
    }

    private fun resolveLocalPackage(
        source: String,
        filter: dynamic,
        found: MutableMap<String, MutableList<Resolved>>,
        metadataSource: String,
        scope: String,
        baseDir: String,
    ) {
        val resolved = resolveFrom(baseDir, source)
        if (!discovery.exists(resolved)) return
        try {
            if (discovery.isFile(resolved)) {
                add(
                    found, "extensions", resolved, metadataSource, scope, "package", true,
                    discovery.dirname(resolved), null, null,
                )
                return
            }
            if (!discovery.isDirectory(resolved)) return
            val collected = collectPackage(resolved, filter, found, metadataSource, scope)
            if (!collected) {
                add(found, "extensions", resolved, metadataSource, scope, "package", true, resolved, null, resolved)
            }
        } catch (_: dynamic) {
        }
    }

    private fun collectPackage(
        root: String,
        filter: dynamic,
        found: MutableMap<String, MutableList<Resolved>>,
        source: String,
        scope: String,
    ): Boolean {
        val manifestPath = discovery.join(root, "package.json")
        val changelog = changelogPath(root, manifestPath)
        val filtered = filter != null && jsTypeOf(filter) == "object" && !isArray(filter) && filter.source != null
        if (filtered) {
            for (type in RESOURCE_TYPES) {
                val patterns = if (missing(filter[type])) null else strings(filter[type])
                if (filter.autoload == false) applyDelta(root, patterns ?: emptyList(), type, found, source, scope, changelog)
                else if (patterns != null) applyFilter(root, patterns, type, found, source, scope, changelog)
                else collectDefault(root, type, found, source, scope, changelog)
            }
            return true
        }
        if (discovery.hasManifestResources(manifestPath)) {
            for (type in RESOURCE_TYPES) {
                addManifest(discovery.readManifestField(manifestPath, type), root, type, found, source, scope, changelog)
            }
            return true
        }
        var hasAny = false
        for (type in RESOURCE_TYPES) {
            val dir = discovery.join(root, type)
            if (!discovery.exists(dir)) continue
            for (file in resourceFiles(dir, type, root)) {
                add(found, type, file, source, scope, "package", true, root, changelog, root)
            }
            hasAny = true
        }
        return hasAny
    }

    private fun collectDefault(
        root: String,
        type: String,
        found: MutableMap<String, MutableList<Resolved>>,
        source: String,
        scope: String,
        changelog: String?,
    ) {
        val manifestPath = discovery.join(root, "package.json")
        val entries = discovery.readManifestField(manifestPath, type)
        if (entries != null) {
            addManifest(entries, root, type, found, source, scope, changelog)
            return
        }
        val dir = discovery.join(root, type)
        if (!discovery.exists(dir)) return
        for (file in resourceFiles(dir, type, root)) {
            add(found, type, file, source, scope, "package", true, root, changelog, root)
        }
    }

    private fun applyFilter(
        root: String,
        patterns: List<String>,
        type: String,
        found: MutableMap<String, MutableList<Resolved>>,
        source: String,
        scope: String,
        changelog: String?,
    ) {
        val files = manifestFiles(root, type)
        if (patterns.isEmpty()) {
            for (file in files) add(found, type, file, source, scope, "package", false, root, changelog, root)
            return
        }
        val enabled = applyPatterns(files, patterns, root)
        for (file in files) add(found, type, file, source, scope, "package", file in enabled, root, changelog, root)
    }

    private fun applyDelta(
        root: String,
        patterns: List<String>,
        type: String,
        found: MutableMap<String, MutableList<Resolved>>,
        source: String,
        scope: String,
        changelog: String?,
    ) {
        if (patterns.isEmpty()) return
        val files = manifestFiles(root, type)
        for ((file, enabled) in autoloadMap(files, patterns, root)) {
            add(found, type, file, source, scope, "package", enabled, root, changelog, root)
        }
    }

    private fun addManifest(
        entries: List<String>?,
        root: String,
        type: String,
        found: MutableMap<String, MutableList<Resolved>>,
        source: String,
        scope: String,
        changelog: String?,
    ) {
        if (entries == null) return
        val files = filesFromManifest(entries, root, type)
        val enabled = applyPatterns(files, entries.filter(::overridePattern), root)
        for (file in files) {
            if (file in enabled) add(found, type, file, source, scope, "package", true, root, changelog, root)
        }
    }

    private fun localEntries(
        entries: List<String>,
        type: String,
        found: MutableMap<String, MutableList<Resolved>>,
        source: String,
        scope: String,
        baseDir: String,
    ) {
        if (entries.isEmpty()) return
        val plain = entries.filter { !overridePattern(it) && !globPattern(it) }
        val files = filesFromPaths(plain.map { resolveFrom(baseDir, it) }, type, null)
        val enabled = applyPatterns(files, entries.filter { overridePattern(it) || globPattern(it) }, baseDir)
        for (file in files) add(found, type, file, source, scope, "top-level", file in enabled, null, null, null)
    }

    private fun autoDiscover(
        found: MutableMap<String, MutableList<Resolved>>,
        global: dynamic,
        project: dynamic,
        trusted: Boolean,
        projectBase: String,
    ) {
        fun addAuto(type: String, paths: List<String>, scope: String, overrides: List<String>, baseDir: String) {
            for (path in paths) {
                add(
                    found, type, path, "auto", scope, "top-level",
                    enabledByOverrides(path, overrides, baseDir), baseDir, null, null,
                )
            }
        }
        if (trusted) {
            addAuto("extensions", autoExtensions(discovery.join(projectBase, "extensions")), "project", strings(project?.extensions), projectBase)
            addAuto("skills", skillEntries(discovery.join(projectBase, "skills"), "pi"), "project", strings(project?.skills), projectBase)
            for (dir in ancestorAgentSkillDirs()) {
                val agentsBase = discovery.dirname(dir)
                addAuto("skills", skillEntries(dir, "agents"), "project", strings(project?.skills), agentsBase)
            }
            addAuto("prompts", autoPrompts(discovery.join(projectBase, "prompts")), "project", strings(project?.prompts), projectBase)
            addAuto("themes", autoThemes(discovery.join(projectBase, "themes")), "project", strings(project?.themes), projectBase)
        }
        addAuto("extensions", autoExtensions(discovery.join(agentDir, "extensions")), "user", strings(global?.extensions), agentDir)
        addAuto("skills", skillEntries(discovery.join(agentDir, "skills"), "pi"), "user", strings(global?.skills), agentDir)
        addAuto("prompts", autoPrompts(discovery.join(agentDir, "prompts")), "user", strings(global?.prompts), agentDir)
        addAuto("themes", autoThemes(discovery.join(agentDir, "themes")), "user", strings(global?.themes), agentDir)
    }

    private fun ancestorAgentSkillDirs(): List<String> {
        val dirs = mutableListOf<String>()
        val start = cwd
        val gitRoot = gitRepoRoot(start)
        var dir = start
        while (true) {
            dirs.add(discovery.join(dir, ".agents", "skills"))
            if (gitRoot != null && discovery.comparison(dir) == discovery.comparison(gitRoot)) break
            val parent = discovery.dirname(dir)
            if (parent == dir) break
            dir = parent
        }
        return dirs
    }

    private fun gitRepoRoot(start: String): String? {
        var dir = start
        while (true) {
            if (discovery.exists(discovery.join(dir, ".git"))) return dir
            val parent = discovery.dirname(dir)
            if (parent == dir) return null
            dir = parent
        }
    }

    private fun autoExtensions(dir: String): List<String> {
        val ignore = IgnoreSet()
        loadIgnore(ignore, dir, dir)
        return discovery.discoveredExtensions(dir) { relative, _ ->
            ignore.ignores(relative, relative.endsWith("/"))
        }
    }

    private fun skillEntries(dir: String, mode: String, bound: String? = null): List<String> =
        collectSkills(dir, mode, IgnoreSet(), dir, bound, mutableSetOf())

    private fun collectSkills(
        dir: String,
        mode: String,
        ignore: IgnoreSet,
        root: String,
        bound: String?,
        visited: MutableSet<String>,
    ): List<String> {
        val entries = mutableListOf<String>()
        if (!discovery.exists(dir) || !discovery.isDirectory(dir)) return entries
        if (bound != null && !discovery.insideRoot(bound, dir)) return entries
        if (!visited.add(discovery.pathKey(dir))) return entries
        loadIgnore(ignore, dir, root)
        val names = try {
            discovery.listed(dir)
        } catch (_: dynamic) {
            return entries
        }
        for (name in names) {
            if (name != "SKILL.md") continue
            val full = discovery.join(dir, name)
            val file = discovery.isFile(full)
            val relative = posix(discovery.relative(root, full), discovery.separator())
            if (file && !ignore.ignores(relative, false) && inBound(bound, full)) {
                entries.add(full)
                return entries
            }
        }
        for (name in names) {
            if (name.startsWith(".") || name == "node_modules") continue
            val full = discovery.join(dir, name)
            val directory = discovery.isDirectory(full)
            val file = discovery.isFile(full)
            val relative = posix(discovery.relative(root, full), discovery.separator())
            val markdown = file && name.endsWith(".md") && !ignore.ignores(relative, false) &&
                ((mode == "pi" && dir == root) || (mode == "agents" && dir != root))
            if (markdown) {
                if (inBound(bound, full)) entries.add(full)
                continue
            }
            if (!directory || ignore.ignores("$relative/", true) || !inBound(bound, full)) continue
            entries.addAll(collectSkills(full, mode, ignore, root, bound, visited))
        }
        return entries
    }

    private fun autoPrompts(dir: String): List<String> = topLevel(dir, ".md")

    private fun autoThemes(dir: String): List<String> = topLevel(dir, ".json")

    private fun topLevel(dir: String, suffix: String): List<String> {
        val entries = mutableListOf<String>()
        if (!discovery.exists(dir) || !discovery.isDirectory(dir)) return entries
        val ignore = IgnoreSet()
        loadIgnore(ignore, dir, dir)
        val names = try {
            discovery.listed(dir)
        } catch (_: dynamic) {
            return entries
        }
        for (name in names) {
            if (name.startsWith(".") || name == "node_modules") continue
            val full = discovery.join(dir, name)
            if (discovery.isFile(full) && name.endsWith(suffix) && !ignore.ignores(name, false)) entries.add(full)
        }
        return entries
    }

    private fun resourceFiles(dir: String, type: String, bound: String? = null): List<String> {
        if (bound != null && !discovery.insideRoot(bound, dir)) return emptyList()
        val files = when (type) {
            "skills" -> skillEntries(dir, "pi", bound)
            "extensions" -> autoExtensions(dir)
            else -> collectFiles(dir, if (type == "themes") ".json" else ".md", bound)
        }
        return if (bound == null) files else files.filter { discovery.insideRoot(bound, it) }
    }

    private fun collectFiles(dir: String, suffix: String, bound: String? = null): List<String> =
        collectFiles(dir, suffix, IgnoreSet(), dir, bound, mutableSetOf())

    private fun collectFiles(
        dir: String,
        suffix: String,
        ignore: IgnoreSet,
        root: String,
        bound: String?,
        visited: MutableSet<String>,
    ): List<String> {
        val files = mutableListOf<String>()
        if (!discovery.exists(dir)) return files
        if (bound != null && !discovery.insideRoot(bound, dir)) return files
        if (!visited.add(discovery.pathKey(dir))) return files
        loadIgnore(ignore, dir, root)
        val names = try {
            discovery.listed(dir)
        } catch (_: dynamic) {
            return files
        }
        for (name in names) {
            if (name.startsWith(".") || name == "node_modules") continue
            val full = discovery.join(dir, name)
            val directory = discovery.isDirectory(full)
            val file = discovery.isFile(full)
            val relative = posix(discovery.relative(root, full), discovery.separator())
            if (ignore.ignores(if (directory) "$relative/" else relative, directory)) continue
            if (!inBound(bound, full)) continue
            if (directory) files.addAll(collectFiles(full, suffix, ignore, root, bound, visited))
            else if (file && name.endsWith(suffix)) files.add(full)
        }
        return files
    }

    private fun filesFromPaths(paths: List<String>, type: String, bound: String?): List<String> {
        val files = mutableListOf<String>()
        for (path in paths) {
            if (!discovery.exists(path) || !inBound(bound, path)) continue
            try {
                if (discovery.isFile(path)) files.add(path)
                else if (discovery.isDirectory(path)) files.addAll(resourceFiles(path, type, bound))
            } catch (_: dynamic) {
            }
        }
        return files
    }

    private fun filesFromManifest(entries: List<String>, root: String, type: String): List<String> {
        val resolved = entries.filter { !overridePattern(it) }.flatMap { entry ->
            if (!globPattern(entry)) {
                val path = discovery.resolve(root, stripDot(entry))
                if (discovery.insideRoot(root, path)) listOf(path) else emptyList()
            } else expandGlob(entry, root)
        }
        return filesFromPaths(resolved, type, root)
    }

    private fun manifestFiles(root: String, type: String): List<String> {
        val entries = discovery.readManifestField(discovery.join(root, "package.json"), type)
        if (!entries.isNullOrEmpty()) {
            val files = filesFromManifest(entries, root, type)
            val patterns = entries.filter(::overridePattern)
            return if (patterns.isEmpty()) files else files.filter { it in applyPatterns(files, patterns, root) }
        }
        val dir = discovery.join(root, type)
        return if (discovery.exists(dir)) resourceFiles(dir, type, root) else emptyList()
    }

    private fun expandGlob(pattern: String, root: String): List<String> {
        val normalized = stripDot(pattern).replace('\\', '/')
        val matches = mutableListOf<String>()
        walkGlob(root, root, matches, mutableSetOf())
        return matches.filter { path ->
            val relative = posix(discovery.relative(root, path), discovery.separator())
            relative.split('/').all { it == ".." || !it.startsWith(".") } &&
                (globMatch(relative, normalized) || globMatch("$relative/", normalized) ||
                    globMatch(relative, normalized.trimEnd('/')))
        }.sorted()
    }

    private fun walkGlob(root: String, dir: String, matches: MutableList<String>, visited: MutableSet<String>) {
        if (!discovery.insideRoot(root, dir) || !visited.add(discovery.pathKey(dir))) return
        val names = try {
            discovery.listed(dir)
        } catch (_: dynamic) {
            return
        }
        for (name in names) {
            val full = discovery.join(dir, name)
            if (!discovery.insideRoot(root, full)) continue
            matches.add(full)
            if (discovery.isDirectory(full)) walkGlob(root, full, matches, visited)
        }
    }

    private fun inBound(bound: String?, path: String): Boolean =
        bound == null || discovery.insideRoot(bound, path)

    private fun applyPatterns(all: List<String>, patterns: List<String>, baseDir: String): Set<String> {
        val includes = mutableListOf<String>()
        val excludes = mutableListOf<String>()
        val forceIncludes = mutableListOf<String>()
        val forceExcludes = mutableListOf<String>()
        for (pattern in patterns) {
            when {
                pattern.startsWith("+") -> forceIncludes.add(pattern.substring(1))
                pattern.startsWith("-") -> forceExcludes.add(pattern.substring(1))
                pattern.startsWith("!") -> excludes.add(pattern.substring(1))
                else -> includes.add(pattern)
            }
        }
        var result = if (includes.isEmpty()) all.toMutableList()
        else all.filter { matchesAny(it, includes, baseDir) }.toMutableList()
        if (excludes.isNotEmpty()) result = result.filter { !matchesAny(it, excludes, baseDir) }.toMutableList()
        for (file in all) {
            if (file !in result && matchesExact(file, forceIncludes, baseDir)) result.add(file)
        }
        if (forceExcludes.isNotEmpty()) result = result.filter { !matchesExact(it, forceExcludes, baseDir) }.toMutableList()
        return result.toSet()
    }

    private fun enabledByOverrides(path: String, patterns: List<String>, baseDir: String): Boolean {
        val overrides = patterns.filter(::overridePattern)
        val excludes = overrides.filter { it.startsWith("!") }.map { it.substring(1) }
        val forceIncludes = overrides.filter { it.startsWith("+") }.map { it.substring(1) }
        val forceExcludes = overrides.filter { it.startsWith("-") }.map { it.substring(1) }
        var enabled = true
        if (excludes.isNotEmpty() && matchesAny(path, excludes, baseDir)) enabled = false
        if (forceIncludes.isNotEmpty() && matchesExact(path, forceIncludes, baseDir)) enabled = true
        if (forceExcludes.isNotEmpty() && matchesExact(path, forceExcludes, baseDir)) enabled = false
        return enabled
    }

    private fun autoloadState(path: String, patterns: List<String>, baseDir: String): Boolean? {
        var state: Boolean? = null
        for (pattern in patterns.filter(::overridePattern)) {
            val target = pattern.substring(1)
            val exact = pattern.startsWith("+") || pattern.startsWith("-")
            val matched = if (exact) matchesExact(path, listOf(target), baseDir) else matchesAny(path, listOf(target), baseDir)
            if (matched) state = !pattern.startsWith("-") && !pattern.startsWith("!")
        }
        return state
    }

    private fun autoloadMap(files: List<String>, patterns: List<String>, baseDir: String): Map<String, Boolean> {
        val result = linkedMapOf<String, Boolean>()
        for (pattern in patterns) {
            val target = if (overridePattern(pattern)) pattern.substring(1) else pattern
            val enabled = !pattern.startsWith("-") && !pattern.startsWith("!")
            val exact = pattern.startsWith("+") || pattern.startsWith("-")
            for (file in files) {
                val matched = if (exact) matchesExact(file, listOf(target), baseDir) else matchesAny(file, listOf(target), baseDir)
                if (matched) result[file] = enabled
            }
        }
        return result
    }

    private fun matchesAny(filePath: String, patterns: List<String>, baseDir: String): Boolean {
        val separator = discovery.separator()
        val relative = posix(discovery.relative(baseDir, filePath), separator)
        val name = discovery.basename(filePath)
        val full = posix(filePath, separator)
        val skill = name == "SKILL.md"
        val parent = if (skill) discovery.dirname(filePath) else null
        val parentRelative = parent?.let { posix(discovery.relative(baseDir, it), separator) }
        val parentName = parent?.let { discovery.basename(it) }
        val parentFull = parent?.let { posix(it, separator) }
        return patterns.any { pattern ->
            val normalized = posix(pattern, separator)
            globMatch(relative, normalized) || globMatch(name, normalized) || globMatch(full, normalized) ||
                (skill && (
                    globMatch(parentRelative ?: "", normalized) ||
                        globMatch(parentName ?: "", normalized) ||
                        globMatch(parentFull ?: "", normalized)
                    ))
        }
    }

    private fun matchesExact(filePath: String, patterns: List<String>, baseDir: String): Boolean {
        if (patterns.isEmpty()) return false
        val separator = discovery.separator()
        val relative = posix(discovery.relative(baseDir, filePath), separator)
        val full = posix(filePath, separator)
        val skill = discovery.basename(filePath) == "SKILL.md"
        val parent = if (skill) discovery.dirname(filePath) else null
        val parentRelative = parent?.let { posix(discovery.relative(baseDir, it), separator) }
        val parentFull = parent?.let { posix(it, separator) }
        return patterns.any { pattern ->
            val normalized = posix(stripDot(pattern), separator)
            normalized == relative || normalized == full ||
                (skill && (normalized == parentRelative || normalized == parentFull))
        }
    }

    private fun changelogPath(root: String, manifestPath: String): String? {
        val declared = if (discovery.exists(manifestPath)) discovery.manifestChangelog(manifestPath) else null
        val relative = declared ?: "CHANGELOG.md"
        if (relative.isEmpty()) return null
        val resolved = discovery.resolve(root, relative)
        if (!discovery.exists(resolved) || !discovery.isFile(resolved)) return null
        val canonicalRoot = discovery.realpath(root)
        val canonicalFile = discovery.realpath(resolved)
        if (!discovery.within(canonicalRoot, canonicalFile) || discovery.pathKey(canonicalRoot) == discovery.pathKey(canonicalFile)) {
            return null
        }
        return resolved
    }

    private fun loadIgnore(ignore: IgnoreSet, dir: String, root: String) {
        val relativeDir = discovery.relative(root, dir)
        val prefix = if (relativeDir.isEmpty() || relativeDir == ".") "" else posix(relativeDir, discovery.separator()) + "/"
        for (name in IGNORE_NAMES) {
            val file = discovery.join(dir, name)
            if (!discovery.exists(file) || !discovery.isFile(file)) continue
            try {
                ignore.add(discovery.read(file).split('\n'), prefix)
            } catch (_: dynamic) {
            }
        }
    }

    private fun add(
        found: MutableMap<String, MutableList<Resolved>>,
        type: String,
        path: String,
        source: String,
        scope: String,
        origin: String,
        enabled: Boolean,
        baseDir: String?,
        changelogPath: String?,
        packageRoot: String?,
    ) {
        if (path.isEmpty()) return
        if (packageRoot != null && !discovery.insideRoot(packageRoot, path)) return
        val list = found.getValue(type)
        if (list.any { it.path == path }) return
        list.add(Resolved(path, enabled, source, scope, origin, baseDir, changelogPath, packageRoot))
    }

    private fun export(found: Map<String, List<Resolved>>, failures: List<dynamic>): dynamic {
        fun rank(item: Resolved): Int {
            if (item.source == "builtin") return 5
            if (item.origin == "package") return 4
            val scopeBase = if (item.scope == "project") 0 else 2
            return scopeBase + if (item.source == "local") 0 else 1
        }
        fun mapped(type: String): Array<dynamic> {
            val seen = mutableSetOf<String>()
            return found.getValue(type).sortedBy(::rank).mapNotNull { item ->
                val key = if (item.path.startsWith(BUILTIN_PREFIX) || (item.path.startsWith("<") && item.path.endsWith(">"))) {
                    item.path
                } else discovery.pathKey(item.path)
                if (!seen.add(key)) null
                else json(
                    "path" to item.path,
                    "enabled" to item.enabled,
                    "metadata" to json(
                        "source" to item.source,
                        "scope" to item.scope,
                        "origin" to item.origin,
                    ).also { metadata ->
                        if (item.baseDir != null) metadata["baseDir"] = item.baseDir
                        if (item.changelogPath != null) metadata["changelogPath"] = item.changelogPath
                        if (item.packageRoot != null) metadata["packageRoot"] = item.packageRoot
                    },
                )
            }.toTypedArray()
        }
        return json(
            "extensions" to mapped("extensions"),
            "skills" to mapped("skills"),
            "prompts" to mapped("prompts"),
            "themes" to mapped("themes"),
            "installFailures" to failures.toTypedArray(),
        )
    }

    private fun dedupePackages(packages: List<Pair<dynamic, String>>): List<Pair<dynamic, String>> {
        val result = mutableListOf<Pair<dynamic, String>>()
        val seen = mutableMapOf<String, Int>()
        for (entry in packages) {
            val identity = packageIdentity(packageSource(entry.first), entry.second)
            val index = seen[identity]
            if (index == null) {
                seen[identity] = result.size
                result.add(entry)
                continue
            }
            val existing = result[index]
            if (existing.second == "project" && entry.second == "user") {
                if (existing.first != null && jsTypeOf(existing.first) == "object" && existing.first.autoload == false) {
                    result.add(entry)
                }
            } else if (entry.second == "project") {
                result[index] = entry
            }
        }
        return result
    }

    private fun autoloadDelta(
        pkg: dynamic,
        scope: String,
        sources: List<Pair<dynamic, String>>,
    ): Pair<String, String>? {
        if (scope != "project" || pkg == null || jsTypeOf(pkg) != "object" || pkg.autoload != false) return null
        val identity = packageIdentity(packageSource(pkg), scope)
        val user = sources.firstOrNull { entry ->
            entry.second == "user" && packageIdentity(packageSource(entry.first), "user") == identity
        } ?: return null
        return packageSource(user.first) to "user"
    }

    private fun packageIdentity(source: String, scope: String): String {
        if (!localSource(source)) return source.trim().lowercase()
        return "local:" + discovery.pathKey(resolveFrom(baseDirFor(scope), source))
    }

    private fun packageSource(pkg: dynamic): String = when {
        pkg is String -> pkg
        pkg != null && pkg.source is String -> pkg.source as String
        else -> ""
    }

    private fun baseDirFor(scope: String): String = when (scope) {
        "project" -> {
            if (!projectTrusted()) error("Project is not trusted; refusing to access project package storage")
            discovery.join(cwd, CONFIG_DIR)
        }
        "user" -> agentDir
        else -> cwd
    }

    private fun projectTrusted(): Boolean =
        settings != null && jsTypeOf(settings.isProjectTrusted) == "function" && settings.isProjectTrusted() == true

    private fun settingsLayer(scope: String): dynamic {
        if (settings == null) return null
        return when {
            scope == "project" && jsTypeOf(settings.getProjectSettings) == "function" -> settings.getProjectSettings()
            scope != "project" && jsTypeOf(settings.getGlobalSettings) == "function" -> settings.getGlobalSettings()
            else -> null
        }
    }

    private fun resolveFrom(base: String, input: String): String {
        val normalized = normalize(input)
        return if (jsTypeOf(host.resolvePath) == "function") host.resolvePath(normalized, base) as String
        else discovery.resolve(base, normalized)
    }

    private fun absolute(input: String): String {
        val normalized = normalize(input)
        return if (jsTypeOf(host.resolvePath) == "function") host.resolvePath(normalized) as String
        else discovery.resolve("", normalized)
    }

    private fun normalize(input: String): String {
        var value = input.trim()
        if (host.platform == "win32") value = windowsShell(value)
        if (value.startsWith("file://") && jsTypeOf(host.fileURLToPath) == "function") {
            return host.fileURLToPath(value) as String
        }
        return value
    }

    private fun windowsShell(path: String): String {
        if ('\\' in path || !path.startsWith("/") || path.startsWith("//")) return path
        val match = Regex("/(?:mnt/|cygdrive/)?([a-z])(?:/(.*))?", RegexOption.IGNORE_CASE).matchEntire(path) ?: return path
        val suffix = match.groupValues[2].replace('/', '\\')
        return match.groupValues[1].uppercase() + ":\\" + suffix
    }

    private fun stripDot(path: String): String =
        if (path.startsWith("./") || path.startsWith(".\\")) path.substring(2) else path

    private fun text(value: dynamic): String? = (value as? String)?.takeIf { it.isNotEmpty() }
}
