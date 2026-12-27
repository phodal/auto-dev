@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve as awaitValue
import cc.unitmesh.autodev.agent.startPromise
import cc.unitmesh.autodev.coding.resources.GitPackageSource
import cc.unitmesh.autodev.coding.resources.LocalPackageSource
import cc.unitmesh.autodev.coding.resources.NpmPackageSource
import cc.unitmesh.autodev.coding.resources.PackageScope
import cc.unitmesh.autodev.coding.resources.PackageSettingsEdit
import cc.unitmesh.autodev.coding.resources.parseGitUrl as parseGitSource
import cc.unitmesh.autodev.coding.resources.parsePackageSource
import kotlinx.serialization.json.JsonElement
import kotlin.js.Promise
import kotlin.js.json

private const val CONFIG_DIR = ".pi"

private fun missing(value: dynamic): Boolean = value == null || jsTypeOf(value) == "undefined"

private fun present(value: dynamic): Boolean = !missing(value)

private fun text(value: dynamic): String? = (value as? String)?.takeIf { it.isNotEmpty() }

private fun exportGit(source: GitPackageSource): dynamic {
    val exported = json(
        "type" to "git",
        "repo" to source.repo,
        "host" to source.host,
        "path" to source.path,
        "pinned" to source.pinned,
    )
    if (source.ref != null) exported["ref"] = source.ref
    return exported
}

/** Parse a git package URL. Returns null when the source is not a supported git URL. */
@JsExport
fun parseGitUrl(source: String): dynamic = parseGitSource(source)?.let(::exportGit)

/**
 * JS package manager facade. Resolve stays on local paths and already installed
 * caches. Install, remove and update run only through explicit host methods.
 */
@JsExport
class JsDefaultPackageManager(private val options: dynamic, private val host: dynamic) {
    private val discovery = JsExtensionDiscovery(host)
    private val homeDir = text(options?.homeDir)?.let { locate(it) }
    private val cwd = absolute(text(options?.cwd) ?: error("cwd is required"))
    private val agentDir = absolute(text(options?.agentDir) ?: error("agentDir is required"))
    private val settings = options?.settingsManager ?: error("settingsManager is required")
    private val local = JsLocalPackagePaths(boundOptions(), host, emitProgress = ::emitProgress)
    private val plan = jsPackagePlan(
        cwd = cwd,
        agentDir = agentDir,
        projectBaseDir = discovery.join(cwd, CONFIG_DIR),
        resolvePath = { input, baseDir -> resolveFrom(baseDir, input) },
        relativePath = { from, to -> host.path.relative(from, to) as String },
        comparisonKey = { path -> comparisonKey(path) },
    )
    private var progress: dynamic = undefined

    init {
        requireHost()
    }

    fun setProgressCallback(callback: dynamic) {
        progress = callback
    }

    fun parseSource(source: String): dynamic = when (val parsed = parsePackageSource(source)) {
        is NpmPackageSource -> json(
            "type" to "npm",
            "spec" to parsed.spec,
            "name" to parsed.name,
            "pinned" to parsed.pinned,
        ).also { exported ->
            if (parsed.version != null) exported["version"] = parsed.version
            if (parsed.range != null) exported["range"] = parsed.range
        }
        is GitPackageSource -> exportGit(parsed)
        is LocalPackageSource -> json("type" to "local", "path" to parsed.path)
    }

    fun getPackageIdentity(source: String, scope: String? = null): String = when (scope) {
        "project" -> {
            assertProjectTrusted()
            plan.identity(source, PackageScope.Project)
        }
        "user" -> plan.identity(source, PackageScope.User)
        else -> plan.identity(source)
    }

    fun resolve(onMissing: dynamic = undefined): Promise<dynamic> = startPromise {
        awaitValue(local.resolve(onMissing))
    }

    fun resolveExtensionSources(sources: dynamic, flags: dynamic = undefined): Promise<dynamic> = startPromise {
        awaitValue(local.resolveExtensionSources(sources, flags))
    }

    fun getInstalledPath(source: String, scope: String): dynamic {
        val parsed = parseSource(source)
        val path = when (parsed.type as String) {
            "npm" -> npmInstallPath(parsed, scope)
            "git" -> gitInstallPath(parsed, scope)
            "local" -> resolveFrom(baseDirFor(scope), parsed.path as String)
            else -> return undefined
        }
        // Resolve explicit host selections first. Pi still exposes existing
        // managed paths for inspection even when their current pin is stale.
        return local.rememberedPath(source, scope) ?: if (exists(path)) path else undefined
    }

    fun listConfiguredPackages(): Array<dynamic> {
        val listed = mutableListOf<dynamic>()
        val user = settingsPackages(readLayer("global"))
        val project = if (projectTrusted()) settingsPackages(readLayer("project")) else emptyList()
        for (entry in plan.listConfigured(user, project)) {
            val exported = json(
                "source" to entry.source,
                "scope" to entry.scope.id,
                "filtered" to entry.filtered,
            )
            val installed = getInstalledPath(entry.source, entry.scope.id)
            if (!missing(installed)) exported["installedPath"] = installed
            listed.add(exported)
        }
        return listed.toTypedArray()
    }

    fun addSourceToSettings(source: String, options: dynamic = undefined): Boolean {
        val scope = settingsScope(options?.local == true)
        if (scope == PackageScope.Project) assertProjectTrusted()
        return editPackages(scope) { packages -> plan.addSource(packages, source, scope) }
    }

    fun removeSourceFromSettings(source: String, options: dynamic = undefined): Boolean {
        val scope = settingsScope(options?.local == true)
        if (scope == PackageScope.Project) assertProjectTrusted()
        val changed = editPackages(scope) { packages -> plan.removeSource(packages, source, scope) }
        if (changed) local.forgetHostInstall(source, scope.id)
        return changed
    }

    fun getNpmInstallPath(source: dynamic, scope: String): String = npmInstallPath(source, scope)

    fun getGitInstallPath(source: dynamic, scope: String): String = gitInstallPath(source, scope)

    fun install(source: String, options: dynamic = undefined): Promise<dynamic> = startPromise {
        installSource(source, options)
        undefined
    }

    fun installAndPersist(source: String, options: dynamic = undefined): Promise<dynamic> = startPromise {
        installSource(source, options)
        addSourceToSettings(source, options)
        undefined
    }

    fun remove(source: String, options: dynamic = undefined): Promise<dynamic> = startPromise {
        removeSource(source, options)
        undefined
    }

    fun removeAndPersist(source: String, options: dynamic = undefined): Promise<dynamic> = startPromise {
        removeSource(source, options)
        removeSourceFromSettings(source, options)
    }

    fun update(source: String? = null): Promise<dynamic> = startPromise {
        val user = settingsPackages(readLayer("global"))
        val project = if (projectTrusted()) settingsPackages(readLayer("project")) else emptyList()
        val selected = try {
            plan.updatableSources(user, project, source?.takeIf { it.isNotEmpty() })
        } catch (failure: IllegalArgumentException) {
            error(failure.message ?: "No matching package found")
        }
        for (entry in selected) {
            if (entry.scope == PackageScope.Project) assertProjectTrusted()
            withProgress("update", entry.source, "Updating ${entry.source}...") {
                val root = callHost("updatePackage", entry.source, entry.scope.id)
                local.refreshHostInstall(entry.source, entry.scope.id, root)
            }
        }
        undefined
    }

    private suspend fun installSource(source: String, options: dynamic) {
        val scope = if (options?.local == true) "project" else "user"
        if (scope == "project") assertProjectTrusted()
        withProgress("install", source, "Installing $source...") {
            when (val parsed = parsePackageSource(source)) {
                is LocalPackageSource -> {
                    val resolved = resolveInput(parsed.path)
                    if (!exists(resolved)) error("Path does not exist: $resolved")
                }
                else -> {
                    val root = callHost("installPackage", source, scope)
                    local.rememberHostInstall(source, scope, root)
                }
            }
        }
    }

    private suspend fun removeSource(source: String, options: dynamic) {
        val scope = if (options?.local == true) "project" else "user"
        if (scope == "project") assertProjectTrusted()
        withProgress("remove", source, "Removing $source...") {
            // Local packages stay on disk; only managed npm/git installs are removed by the host.
            if (parsePackageSource(source) !is LocalPackageSource) {
                callHost("removePackage", source, scope)
            }
            local.forgetHostInstall(source, scope)
        }
    }

    private suspend fun withProgress(action: String, source: String, message: String, operation: suspend () -> Unit) {
        emitProgress("start", action, source, message)
        try {
            operation()
            emitProgress("complete", action, source, null)
        } catch (failure: dynamic) {
            val text = failure?.message as? String ?: "package $action failed"
            emitProgress("error", action, source, text)
            throw failure
        }
    }

    private fun emitProgress(type: String, action: String, source: String, message: String?) {
        if (missing(progress) || jsTypeOf(progress) != "function") return
        val event = json("type" to type, "action" to action, "source" to source)
        if (message != null) event["message"] = message
        progress(event)
    }

    private suspend fun callHost(method: String, source: String, scope: String): dynamic {
        val fn = host[method]
        if (missing(fn) || jsTypeOf(fn) != "function") {
            error("Package install, remove and update require an explicit host")
        }
        return awaitValue(fn.call(host, json("source" to source, "scope" to scope)))
    }

    private fun boundOptions(): dynamic {
        val bound = js("Object").assign(json(), options)
        val view = js("({})")
        view.isProjectTrusted = { projectTrusted() }
        view.getGlobalSettings = { readLayer("global") }
        view.getProjectSettings = { if (projectTrusted()) readLayer("project") else json() }
        bound.settingsManager = view
        bound.cwd = cwd
        bound.agentDir = agentDir
        if (homeDir != null) bound.homeDir = homeDir
        return bound
    }

    private fun packagesOf(scope: PackageScope) =
        settingsPackages(readLayer(if (scope == PackageScope.Project) "project" else "global"))

    private fun npmInstallPath(source: dynamic, scope: String): String {
        val name = source.name as? String ?: error("Expected an npm package source")
        if (scope == "temporary") return discovery.join(temporaryDir("npm"), "node_modules", name)
        if (scope == "project") {
            assertProjectTrusted()
            return discovery.join(discovery.join(discovery.join(cwd, CONFIG_DIR), "npm"), "node_modules", name)
        }
        return discovery.join(discovery.join(agentDir, "npm"), "node_modules", name)
    }

    private fun gitInstallPath(source: dynamic, scope: String): String {
        val hostName = source.host as? String ?: error("Expected a git package source")
        val repoPath = source.path as? String ?: error("Expected a git package source")
        if (scope == "temporary") {
            val ref = source.ref as? String
            return temporaryDir("git-$hostName", repoPath, ref)
        }
        val root = if (scope == "project") {
            assertProjectTrusted()
            discovery.join(discovery.join(cwd, CONFIG_DIR), "git")
        } else discovery.join(agentDir, "git")
        return managedPath(root, hostName, repoPath)
    }

    private fun temporaryDir(prefix: String, suffix: String? = null, ref: String? = null): String {
        val root = managedPath(discovery.join(discovery.join(agentDir, "tmp"), "extensions"), prefix)
        val material = "$prefix-${suffix ?: ""}${if (ref.isNullOrEmpty()) "" else "@$ref"}"
        return managedPath(root, sha256Hex(material).take(8), suffix ?: "")
    }

    private fun managedPath(root: String, vararg parts: String): String {
        val resolvedRoot = discovery.resolve("", root)
        var resolvedPath = resolvedRoot
        for (part in parts) {
            if (part.isEmpty()) continue
            resolvedPath = host.path.resolve(resolvedPath, part) as String
        }
        val separator = host.path.sep as String
        if (resolvedPath != resolvedRoot && !resolvedPath.startsWith(resolvedRoot + separator)) {
            error("Refusing to use path outside package install root: $resolvedPath")
        }
        return resolvedPath
    }

    private fun sha256Hex(value: String): String {
        if (jsTypeOf(host.hashSha256) != "function") error("host.hashSha256 is required")
        return host.hashSha256(value) as String
    }

    private fun editPackages(
        scope: PackageScope,
        edit: (List<JsonElement>) -> PackageSettingsEdit,
    ): Boolean {
        if (scope == PackageScope.Project) assertProjectTrusted()
        val layer = if (scope == PackageScope.Project) "project" else "global"
        if (jsTypeOf(settings.editPackages) == "function") {
            var changed = false
            val written = settings.editPackages(layer) { current: dynamic ->
                val result = edit(settingsPackages(json("packages" to current)))
                changed = result.changed
                exportPackages(result.packages).toTypedArray()
            }
            if (written == false) error("Settings write failed")
            return changed
        }
        val result = edit(packagesOf(scope))
        if (result.changed) writePackages(scope, exportPackages(result.packages))
        return result.changed
    }

    private fun writePackages(scope: PackageScope, packages: List<dynamic>) {
        if (scope == PackageScope.Project) assertProjectTrusted()
        val array = packages.toTypedArray()
        val layer = if (scope == PackageScope.Project) "project" else "global"
        val written = when {
            scope == PackageScope.Project && jsTypeOf(settings.setProjectPackages) == "function" ->
                settings.setProjectPackages(array)
            scope != PackageScope.Project && jsTypeOf(settings.setPackages) == "function" ->
                settings.setPackages(array)
            jsTypeOf(settings.setValue) == "function" ->
                settings.setValue("packages", array, layer)
            jsTypeOf(settings.set) == "function" ->
                settings.set(layer, arrayOf("packages"), JSON.stringify(array))
            jsTypeOf(settings.patch) == "function" ->
                settings.patch(layer, JSON.stringify(json("packages" to array)))
            else -> error("settingsManager cannot write packages")
        }
        if (written == false) error("Settings write failed")
    }

    private fun readLayer(scope: String): dynamic {
        val value = when {
            scope == "project" && jsTypeOf(settings.getProjectSettings) == "function" -> settings.getProjectSettings()
            scope != "project" && jsTypeOf(settings.getGlobalSettings) == "function" -> settings.getGlobalSettings()
            jsTypeOf(settings.snapshot) == "function" -> settings.snapshot(scope)
            else -> null
        }
        return asObject(value)
    }

    private fun asObject(value: dynamic): dynamic = when {
        missing(value) -> json()
        value is String -> if ((value as String).isEmpty()) json() else js("JSON").parse(value)
        else -> value
    }

    private fun projectTrusted(): Boolean = when {
        jsTypeOf(settings.isProjectTrusted) == "function" -> settings.isProjectTrusted() == true
        jsTypeOf(settings.isTrusted) == "function" -> settings.isTrusted() == true
        else -> false
    }

    private fun baseDirFor(scope: String): String = when (scope) {
        "project" -> {
            assertProjectTrusted()
            discovery.join(cwd, CONFIG_DIR)
        }
        "user" -> agentDir
        else -> cwd
    }

    private fun assertProjectTrusted() {
        if (!projectTrusted()) error("Project is not trusted; refusing to access project package storage")
    }

    private fun resolveInput(input: String): String = resolveFrom(cwd, input)

    private fun resolveFrom(base: String, input: String): String {
        val normalized = expandHome(normalize(input))
        return if (jsTypeOf(host.resolvePath) == "function") {
            host.resolvePath(normalized, base, json("trim" to true, "expandTilde" to false)) as String
        } else discovery.resolve(base, normalized)
    }

    private fun absolute(input: String): String = locate(expandHome(normalize(input)), normalized = true)

    private fun locate(input: String, normalized: Boolean = false): String {
        val value = if (normalized) input else normalize(input)
        if (jsTypeOf(host.resolvePath) != "function") return discovery.resolve("", value)
        val base = if (jsTypeOf(host.path?.resolve) == "function") host.path.resolve(".") as String else value
        return host.resolvePath(value, base, json("trim" to true, "expandTilde" to false)) as String
    }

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

    private fun comparisonKey(path: String): String {
        val resolved = discovery.resolve("", path)
        return if (host.platform == "win32") resolved.lowercase() else resolved
    }

    private fun exists(path: String): Boolean = try {
        host.fs.existsSync(path) == true
    } catch (_: dynamic) {
        false
    }

    private fun requireHost() {
        check(present(host) && jsTypeOf(host) == "object") { "Package manager host is required" }
        check(present(host.fs) && jsTypeOf(host.fs.existsSync) == "function") { "Package manager host.fs is required" }
        check(present(host.path) && jsTypeOf(host.path.join) == "function") { "Package manager host.path is required" }
        check(text(host.path.sep) != null) { "Package manager host.path.sep is required" }
        for (name in listOf("resolve", "relative", "dirname", "basename")) {
            check(jsTypeOf(host.path[name]) == "function") { "Package manager host.path.$name is required" }
        }
    }
}
