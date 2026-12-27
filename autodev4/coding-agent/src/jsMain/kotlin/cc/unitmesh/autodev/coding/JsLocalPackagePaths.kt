package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve as awaitValue
import cc.unitmesh.autodev.agent.startPromise
import cc.unitmesh.autodev.coding.resources.GitPackageSource
import cc.unitmesh.autodev.coding.resources.IgnoreRules
import cc.unitmesh.autodev.coding.resources.LocalPackageSource
import cc.unitmesh.autodev.coding.resources.NpmPackageSource
import cc.unitmesh.autodev.coding.resources.ResourceMatchPath
import cc.unitmesh.autodev.coding.resources.applyPatterns as applyResourcePatterns
import cc.unitmesh.autodev.coding.resources.autoloadMap as autoloadResourceMap
import cc.unitmesh.autodev.coding.resources.autoloadState as resourceAutoloadState
import cc.unitmesh.autodev.coding.resources.enabledByOverrides as resourceEnabledByOverrides
import cc.unitmesh.autodev.coding.resources.globCollectMatch
import cc.unitmesh.autodev.coding.resources.globPattern
import cc.unitmesh.autodev.coding.resources.overridePattern
import cc.unitmesh.autodev.coding.resources.gitCheckoutMatches
import cc.unitmesh.autodev.coding.resources.parsePackageSource
import cc.unitmesh.autodev.coding.resources.resourcePosix
import cc.unitmesh.autodev.coding.resources.satisfiesPackageVersion
import cc.unitmesh.autodev.coding.resources.stripDotPrefix
import kotlin.js.Promise
import kotlin.js.json

private const val CONFIG_DIR = ".pi"
private const val BUILTIN_PREFIX = "builtin:"
private val RESOURCE_TYPES = listOf("extensions", "skills", "prompts", "themes")
private val REMOTE_PREFIXES = listOf("npm:", "git:", "github:", "http:", "https:", "ssh:", "git@")
private val IGNORE_NAMES = listOf(".gitignore", ".ignore", ".fdignore")

private fun missing(value: dynamic): Boolean = value == null || jsTypeOf(value) == "undefined"

private fun isArray(value: dynamic): Boolean = js("Array").isArray(value) == true

private fun items(value: dynamic): List<dynamic> =
    if (missing(value) || value.length == null) emptyList() else List(value.length as Int) { value[it] }

private fun strings(value: dynamic): List<String> =
    items(value).mapNotNull { it as? String }

private fun posix(path: String, separator: String): String = resourcePosix(path, separator)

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
 * Trusted local ResolvedPaths for Node. Landed npm and git caches are read-only.
 * Missing remotes install only through an explicit host after onMissing allows it.
 * Project files and settings are read only when isProjectTrusted() is true.
 */
internal class JsLocalPackagePaths(
    private val options: dynamic,
    private val host: dynamic,
    private val installOnMissing: Boolean = false,
    private val emitProgress: (String, String, String, String?) -> Unit = { _, _, _, _ -> },
) {
    private val discovery = JsExtensionDiscovery(host)
    // Explicit homeDir only. Never read HOME, os.homedir, or host.homeDir.
    private val homeDir = text(options?.homeDir)?.let { locate(it) }
    private val cwd = absolute(text(options?.cwd) ?: error("cwd is required"))
    private val agentDir = absolute(text(options?.agentDir) ?: error("agentDir is required"))
    private val settings = options?.settingsManager
    private val builtins = strings(options?.builtinExtensions)
    private data class InstallKey(val scope: String, val identity: String, val version: String?)
    private val installs = mutableMapOf<InstallKey, String>()

    fun resolve(onMissing: dynamic = undefined): Promise<dynamic> = startPromise {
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
        resolvePackages(selected, found, failures, onMissing)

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
        resolvePackages(packages, found, failures, undefined)
        export(found, failures)
    }

    private suspend fun resolvePackages(
        sources: List<Pair<dynamic, String>>,
        found: MutableMap<String, MutableList<Resolved>>,
        failures: MutableList<dynamic>,
        onMissing: dynamic,
    ) {
        for ((pkg, scope) in sources) {
            val source = packageSource(pkg)
            val delta = autoloadDelta(pkg, scope, sources)
            val resolvedSource = delta?.first ?: source
            val resolvedScope = delta?.second ?: scope
            val baseDir = baseDirFor(resolvedScope)
            val location = when (val parsed = parsePackageSource(resolvedSource)) {
                is LocalPackageSource -> {
                    // A malformed remote or unsupported URL is never a filesystem path.
                    if (REMOTE_PREFIXES.any { resolvedSource.trimStart().startsWith(it, ignoreCase = true) }) {
                        failures.add(json("source" to source, "scope" to scope, "message" to "unsupported remote package source"))
                        continue
                    }
                    parsed.path
                }
                is NpmPackageSource -> {
                    val cached = rememberedPath(resolvedSource, resolvedScope)
                        ?: cachedNpmPackage(parsed, resolvedScope)
                    cached ?: requestPackage(resolvedSource, resolvedScope, failures, onMissing) ?: continue
                }
                is GitPackageSource -> {
                    val cached = rememberedPath(resolvedSource, resolvedScope)
                        ?: cachedGitPackage(parsed, resolvedScope)
                    cached ?: requestPackage(resolvedSource, resolvedScope, failures, onMissing) ?: continue
                }
            }
            resolveLocalPackage(location, pkg, found, source, scope, baseDir)
        }
    }

    // Read packages already materialized under the managed install root. Range
    // matching uses the installed version; dist-tags accept any landed version.
    private fun cachedNpmPackage(source: NpmPackageSource, scope: String): String? {
        val installRoot = npmInstallRoot(scope) ?: return null
        val root = managedChild(installRoot, "node_modules", source.name) ?: return null
        val bounded = boundedCache(installRoot, root) ?: return null
        return if (npmManifestMatches(source, bounded)) bounded else null
    }

    private fun cachedGitPackage(source: GitPackageSource, scope: String): String? {
        if (scope == "temporary") {
            val root = temporaryGitPath(source) ?: return null
            val installRoot = gitCacheRoot(scope) ?: return null
            val bounded = boundedCache(installRoot, root) ?: return null
            return if (gitCacheMatches(source, bounded)) bounded else null
        }
        val installRoot = gitInstallRoot(scope) ?: return null
        val root = managedChild(installRoot, source.host, source.path) ?: return null
        val bounded = boundedCache(installRoot, root) ?: return null
        return if (gitCacheMatches(source, bounded)) bounded else null
    }

    private suspend fun requestPackage(
        source: String,
        scope: String,
        failures: MutableList<dynamic>,
        onMissing: dynamic,
    ): String? {
        val action = when {
            jsTypeOf(onMissing) == "function" -> awaitValue(onMissing(source)) as? String
                ?: error("Invalid missing package action")
            installOnMissing -> "install"
            else -> null
        }
        when (action) {
            "skip" -> return null
            "error" -> error("Missing source: $source")
            "install", null -> Unit
            else -> error("Invalid missing package action")
        }
        if (action != "install") {
            failures.add(json("source" to source, "scope" to scope, "message" to "unsupported remote package source"))
            return null
        }
        emitProgress("start", "install", source, "Installing $source...")
        try {
            if (jsTypeOf(host.installPackage) != "function") {
                error("Package install, remove and update require an explicit host")
            }
            val root = awaitValue(host.installPackage(json("source" to source, "scope" to scope)))
            require(root is String && host.path.isAbsolute(root) == true && discovery.isDirectory(root)) {
                "Package host must supply an installed directory"
            }
            val accepted = rememberInstall(source, scope, root)
            emitProgress("complete", "install", source, null)
            return accepted
        } catch (e: dynamic) {
            val message = e?.message as? String ?: "package installation failed"
            emitProgress("error", "install", source, message)
            failures.add(json("source" to source, "scope" to scope, "message" to message))
            return null
        }
    }

    // Hosts may return any absolute package directory. Managed npm leaves still
    // cannot escape the install root, and npm manifests must match name and range.
    // Every pinned git checkout must match its ref, including host-selected paths.
    private fun verifiedInstall(source: String, scope: String, root: String): String {
        when (val parsed = parsePackageSource(source)) {
            is NpmPackageSource -> {
                val installRoot = npmInstallRoot(scope)
                val located = if (installRoot != null && lexicallyInside(installRoot, root)) {
                    boundedCache(installRoot, root) ?: error("Installed npm package escaped the install root")
                } else root
                if (!npmManifestMatches(parsed, located)) error("Installed npm package does not match $source")
                return located
            }
            is GitPackageSource -> {
                val installRoot = gitCacheRoot(scope)
                val located = if (installRoot != null && lexicallyInside(installRoot, root)) {
                    boundedCache(installRoot, root) ?: error("Installed git package escaped the install root")
                } else root
                if (!gitCacheMatches(parsed, located)) error("Installed git package does not match $source")
                return located
            }
            else -> return root
        }
    }

    internal fun rememberedPath(source: String, scope: String): String? {
        val key = installKey(source, scope)
        val path = installs[key] ?: return null
        val verified = verifiedOrNull(source, scope, path)
        if (verified == null) {
            installs.remove(key)
            return null
        }
        return verified
    }

    internal fun rememberHostInstall(source: String, scope: String, root: dynamic) {
        if (missing(root)) return
        val path = text(root) ?: error("Package host must supply an installed directory")
        require(host.path.isAbsolute(path) == true && discovery.isDirectory(path)) {
            "Package host must supply an installed directory"
        }
        rememberInstall(source, scope, path)
    }

    internal fun refreshHostInstall(source: String, scope: String, root: dynamic) {
        if (!missing(root)) {
            rememberHostInstall(source, scope, root)
            return
        }
        rememberedPath(source, scope)
    }

    internal fun forgetHostInstall(source: String, scope: String) {
        val match = installKey(source, scope)
        installs.keys.removeAll { it.scope == match.scope && it.identity == match.identity }
    }

    private fun rememberInstall(source: String, scope: String, root: String): String {
        val accepted = verifiedInstall(source, scope, root)
        installs[installKey(source, scope)] = accepted
        return accepted
    }

    private fun verifiedOrNull(source: String, scope: String, root: String): String? {
        if (host.path.isAbsolute(root) != true || !discovery.isDirectory(root)) return null
        return try {
            verifiedInstall(source, scope, root)
        } catch (_: dynamic) {
            null
        }
    }

    private fun installKey(source: String, scope: String): InstallKey = when (val parsed = parsePackageSource(source)) {
        is NpmPackageSource -> InstallKey(scope, "npm:${parsed.name}", parsed.version)
        is GitPackageSource -> InstallKey(scope, "git:${parsed.host}/${parsed.path}", parsed.ref)
        is LocalPackageSource -> InstallKey(scope, "local:${parsed.path}", null)
    }

    private fun npmManifestMatches(source: NpmPackageSource, root: String): Boolean {
        val manifest = discovery.join(root, "package.json")
        if (!discovery.isFile(manifest) || !discovery.insideRoot(root, manifest)) return false
        val metadata = try {
            js("JSON").parse(discovery.read(manifest).removePrefix("\uFEFF"))
        } catch (_: dynamic) {
            return false
        }
        if (missing(metadata) || jsTypeOf(metadata) != "object" || isArray(metadata)) return false
        val installedName = metadata.name as? String
        val installedVersion = metadata.version as? String
        if (installedName != source.name || installedVersion.isNullOrEmpty()) return false
        return npmVersionMatches(source, installedVersion)
    }

    // Dist-tags still accept any landed version. Legal ranges, including
    // prerelease, use PackageVersions. Unrecognized range syntax is a miss.
    private fun npmVersionMatches(source: NpmPackageSource, installedVersion: String): Boolean {
        val requested = source.version ?: return true
        if (source.range != null) {
            return satisfiesPackageVersion(installedVersion, requested)
        }
        return npmDistTag(requested)
    }

    private fun npmDistTag(value: String): Boolean {
        if (value.isEmpty()) return false
        val first = value[0]
        if (first !in 'A'..'Z' && first !in 'a'..'z') return false
        return value.all { it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' || it == '.' || it == '_' || it == '-' }
    }

    private fun npmInstallRoot(scope: String): String? = when (scope) {
        "project" -> discovery.join(baseDirFor("project"), "npm")
        "user" -> discovery.join(agentDir, "npm")
        "temporary" -> temporaryDir("npm")
        else -> null
    }

    private fun gitInstallRoot(scope: String): String? = when (scope) {
        "project" -> discovery.join(baseDirFor("project"), "git")
        "user" -> discovery.join(agentDir, "git")
        else -> null
    }

    private fun gitCacheRoot(scope: String): String? =
        if (scope == "temporary") discovery.join(discovery.join(agentDir, "tmp"), "extensions")
        else gitInstallRoot(scope)

    private fun temporaryDir(prefix: String): String? {
        if (jsTypeOf(host.hashSha256) != "function") return null
        val hash = (host.hashSha256("$prefix-") as String).take(8)
        val extensions = discovery.join(discovery.join(agentDir, "tmp"), "extensions")
        return managedChild(extensions, prefix, hash)
    }

    private fun temporaryGitPath(source: GitPackageSource): String? {
        if (jsTypeOf(host.hashSha256) != "function") return null
        val prefix = "git-${source.host}"
        val material = "$prefix-${source.path}${if (source.ref.isNullOrEmpty()) "" else "@${source.ref}"}"
        val hash = (host.hashSha256(material) as String).take(8)
        val extensions = discovery.join(discovery.join(agentDir, "tmp"), "extensions")
        return managedChild(extensions, prefix, hash, source.path)
    }

    private fun managedChild(root: String, vararg parts: String): String? {
        var resolved = discovery.resolve("", root)
        val resolvedRoot = resolved
        for (part in parts) {
            if (part.isEmpty()) continue
            for (segment in part.split('/', '\\')) {
                if (segment.isEmpty() || segment == ".") continue
                if (segment == "..") return null
                resolved = discovery.join(resolved, segment)
            }
        }
        return if (lexicallyInside(resolvedRoot, resolved)) resolved else null
    }

    private fun boundedCache(installRoot: String, candidate: String): String? {
        if (!discovery.exists(candidate) || !discovery.isDirectory(candidate)) return null
        if (!lexicallyInside(installRoot, candidate)) return null
        if (!discovery.insideRoot(installRoot, candidate)) return null
        return candidate
    }

    private fun lexicallyInside(root: String, candidate: String): Boolean {
        val resolvedRoot = discovery.comparison(discovery.resolve("", root))
        val resolvedPath = discovery.comparison(discovery.resolve("", candidate))
        if (resolvedPath == resolvedRoot) return true
        val separator = discovery.separator()
        val prefix = if (resolvedRoot.endsWith(separator)) resolvedRoot else resolvedRoot + separator
        return resolvedPath.startsWith(prefix)
    }

    // Pinned git caches are accepted only when HEAD matches the requested ref.
    // Reads stay inside the checkout and never spawn git or follow escaped pointers.
    private fun gitCacheMatches(source: GitPackageSource, root: String): Boolean {
        val ref = source.ref?.takeIf { it.isNotEmpty() } ?: return true
        val gitDir = locateGitDir(root) ?: return false
        return gitCheckoutMatches(ref, { readGitFile(gitDir, it) }) { id -> readGitObject(gitDir, id) }
    }

    private fun readGitObject(gitDir: String, id: String): String? {
        if (jsTypeOf(host.readLooseGitObject) != "function") return null
        val path = managedChild(gitDir, "objects", id.take(2), id.drop(2)) ?: return null
        if (!discovery.isFile(path) || !discovery.insideRoot(gitDir, path)) return null
        return try {
            host.readLooseGitObject(path, id) as? String
        } catch (_: dynamic) {
            null
        }
    }

    private fun locateGitDir(root: String): String? {
        val marker = discovery.join(root, ".git")
        if (!discovery.exists(marker)) return null
        if (!lexicallyInside(root, marker) || !discovery.insideRoot(root, marker)) return null
        if (discovery.isDirectory(marker)) return marker
        if (!discovery.isFile(marker)) return null
        val text = try {
            discovery.read(marker).trim()
        } catch (_: dynamic) {
            return null
        }
        if (!text.startsWith("gitdir:")) return null
        val target = discovery.resolve(root, text.substring(7).trim())
        if (target.isEmpty()) return null
        if (!lexicallyInside(root, target) || !discovery.insideRoot(root, target)) return null
        return if (discovery.isDirectory(target)) target else null
    }

    private fun readGitFile(gitDir: String, relative: String): String? {
        val path = managedChild(gitDir, relative) ?: return null
        if (!discovery.isFile(path) || !discovery.insideRoot(gitDir, path)) return null
        return try {
            discovery.read(path).trim().takeIf { it.isNotEmpty() }
        } catch (_: dynamic) {
            null
        }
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

    private fun sameLocation(left: String, right: String): Boolean =
        discovery.comparison(discovery.resolve("", left)) == discovery.comparison(discovery.resolve("", right)) ||
            discovery.pathKey(left) == discovery.pathKey(right)

    private fun userAgentsSkillsDir(): String? =
        homeDir?.let { discovery.join(discovery.join(it, ".agents"), "skills") }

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
        val userAgentsDir = userAgentsSkillsDir()
        if (trusted) {
            addAuto("extensions", autoExtensions(discovery.join(projectBase, "extensions")), "project", strings(project?.extensions), projectBase)
            addAuto("skills", skillEntries(discovery.join(projectBase, "skills"), "pi"), "project", strings(project?.skills), projectBase)
            for (dir in ancestorAgentSkillDirs()) {
                if (userAgentsDir != null && sameLocation(dir, userAgentsDir)) continue
                val agentsBase = discovery.dirname(dir)
                addAuto("skills", skillEntries(dir, "agents"), "project", strings(project?.skills), agentsBase)
            }
            addAuto("prompts", autoPrompts(discovery.join(projectBase, "prompts")), "project", strings(project?.prompts), projectBase)
            addAuto("themes", autoThemes(discovery.join(projectBase, "themes")), "project", strings(project?.themes), projectBase)
        }
        addAuto("extensions", autoExtensions(discovery.join(agentDir, "extensions")), "user", strings(global?.extensions), agentDir)
        addAuto("skills", skillEntries(discovery.join(agentDir, "skills"), "pi"), "user", strings(global?.skills), agentDir)
        if (userAgentsDir != null) {
            val userAgentsBase = discovery.dirname(userAgentsDir)
            addAuto("skills", skillEntries(userAgentsDir, "agents"), "user", strings(global?.skills), userAgentsBase)
        }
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
        val ignore = IgnoreRules()
        loadIgnore(ignore, dir, dir)
        return discovery.discoveredExtensions(dir) { relative, directory ->
            ignore.ignores(relative, directory)
        }
    }

    private fun skillEntries(dir: String, mode: String, bound: String? = null): List<String> =
        collectSkills(dir, mode, IgnoreRules(), dir, bound, mutableSetOf())

    private fun collectSkills(
        dir: String,
        mode: String,
        ignore: IgnoreRules,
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
        val ignore = IgnoreRules()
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
        collectFiles(dir, suffix, IgnoreRules(), dir, bound, mutableSetOf())

    private fun collectFiles(
        dir: String,
        suffix: String,
        ignore: IgnoreRules,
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
                val path = discovery.resolve(root, stripDotPrefix(entry))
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
        val matches = mutableListOf<String>()
        walkGlob(root, root, matches, mutableSetOf())
        return matches.filter { path ->
            globCollectMatch(posix(discovery.relative(root, path), discovery.separator()), pattern)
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

    private fun matchPath(filePath: String, baseDir: String): ResourceMatchPath {
        val separator = discovery.separator()
        val name = discovery.basename(filePath)
        val parent = if (name == "SKILL.md") discovery.dirname(filePath) else null
        return ResourceMatchPath(
            relative = posix(discovery.relative(baseDir, filePath), separator),
            name = name,
            full = posix(filePath, separator),
            parentRelative = parent?.let { posix(discovery.relative(baseDir, it), separator) },
            parentName = parent?.let { discovery.basename(it) },
            parentFull = parent?.let { posix(it, separator) },
        )
    }

    private fun expandedPatterns(patterns: List<String>): List<String> =
        if (homeDir == null) patterns else patterns.map { pattern ->
            if (pattern.isEmpty()) pattern
            else {
                val mark = pattern[0]
                if (mark == '!' || mark == '+' || mark == '-') mark + expandHome(pattern.substring(1))
                else expandHome(pattern)
            }
        }

    private fun applyPatterns(all: List<String>, patterns: List<String>, baseDir: String): Set<String> =
        applyResourcePatterns(all, expandedPatterns(patterns), discovery.separator()) { matchPath(it, baseDir) }

    private fun enabledByOverrides(path: String, patterns: List<String>, baseDir: String): Boolean =
        resourceEnabledByOverrides(matchPath(path, baseDir), expandedPatterns(patterns), discovery.separator())

    private fun autoloadState(path: String, patterns: List<String>, baseDir: String): Boolean? =
        resourceAutoloadState(matchPath(path, baseDir), expandedPatterns(patterns), discovery.separator())

    private fun autoloadMap(files: List<String>, patterns: List<String>, baseDir: String): Map<String, Boolean> =
        autoloadResourceMap(files, expandedPatterns(patterns), discovery.separator()) { matchPath(it, baseDir) }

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

    private fun loadIgnore(ignore: IgnoreRules, dir: String, root: String) {
        val relativeDir = discovery.relative(root, dir)
        val prefix = if (relativeDir.isEmpty() || relativeDir == ".") "" else posix(relativeDir, discovery.separator()) + "/"
        for (name in IGNORE_NAMES) {
            val file = discovery.join(dir, name)
            if (!discovery.exists(file) || !discovery.isFile(file)) continue
            try {
                ignore.add(prefix, discovery.read(file).split('\n'))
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

    private fun packageIdentity(source: String, scope: String): String =
        when (val parsed = parsePackageSource(source)) {
            is NpmPackageSource -> "npm:${parsed.name}"
            is GitPackageSource -> "git:${parsed.host}/${parsed.path}"
            is LocalPackageSource -> "local:" + discovery.pathKey(resolveFrom(baseDirFor(scope), parsed.path))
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
        val normalized = expandHome(normalize(input))
        return if (jsTypeOf(host.resolvePath) == "function") {
            host.resolvePath(normalized, base, pathOptions()) as String
        } else discovery.resolve(base, normalized)
    }

    private fun absolute(input: String): String = locate(expandHome(normalize(input)), normalized = true)

    private fun locate(input: String, normalized: Boolean = false): String {
        val value = if (normalized) input else normalize(input)
        if (jsTypeOf(host.resolvePath) != "function") return discovery.resolve("", value)
        val base = if (jsTypeOf(host.path?.resolve) == "function") host.path.resolve(".") as String else value
        return host.resolvePath(value, base, pathOptions()) as String
    }

    // Host resolvePath must not fill in a process home when homeDir was omitted.
    private fun pathOptions(): dynamic = json("trim" to true, "expandTilde" to false)

    private fun expandHome(path: String): String {
        val home = homeDir ?: return path
        if (path == "~") return home
        if (path.startsWith("~/") || (host.platform == "win32" && path.startsWith("~\\"))) {
            return discovery.join(home, path.substring(2))
        }
        return path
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

    private fun text(value: dynamic): String? = (value as? String)?.takeIf { it.isNotEmpty() }
}
