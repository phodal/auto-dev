package cc.unitmesh.autodev.coding.resources

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

enum class PackageScope(val id: String) {
    User("user"),
    Project("project"),
}

data class PackageSettingsEdit(
    val packages: List<JsonElement>,
    val changed: Boolean,
)

data class ScopedPackageSource(
    val pkg: JsonElement,
    val scope: PackageScope,
)

data class ConfiguredPackageRef(
    val source: String,
    val scope: PackageScope,
    val filtered: Boolean,
)

data class PackageUpdateSource(
    val source: String,
    val scope: PackageScope,
)

data class PackageCheckSource(
    val source: String,
    val displayName: String,
    val type: String,
    val scope: PackageScope,
)

/**
 * Host-injected path rules. [resolvePath] must match Pi resolvePath(input, base, trim=true).
 * This type never reads HOME, settings files, npm, or git.
 */
class PackagePlan(
    val cwd: String,
    val agentDir: String,
    val projectBaseDir: String,
    private val resolvePath: (input: String, baseDir: String) -> String,
    private val relativePath: (from: String, to: String) -> String,
    private val comparisonKey: (absolutePath: String) -> String,
    private val semver: NpmSemver = NpmSemver(),
) {
    fun packagesFrom(settings: JsonObject): List<JsonElement> =
        (settings["packages"] as? JsonArray)?.toList().orEmpty()

    fun addSource(packages: List<JsonElement>, source: String, scope: PackageScope): PackageSettingsEdit {
        val normalized = normalizeForSettings(source, scope)
        val matchIndex = packages.indexOfFirst { sourcesMatch(it, source, scope) }
        if (matchIndex >= 0) {
            val existing = packages[matchIndex]
            if (sourceText(existing) == normalized) return PackageSettingsEdit(packages, false)
            val next = packages.toMutableList()
            next[matchIndex] = replaceSource(existing, normalized)
            return PackageSettingsEdit(next, true)
        }
        return PackageSettingsEdit(packages + JsonPrimitive(normalized), true)
    }

    fun removeSource(packages: List<JsonElement>, source: String, scope: PackageScope): PackageSettingsEdit {
        val next = packages.filterNot { sourcesMatch(it, source, scope) }
        return PackageSettingsEdit(next, next.size != packages.size)
    }

    fun mergeConfigured(project: List<JsonElement>, user: List<JsonElement>): List<ScopedPackageSource> {
        val collected = project.map { ScopedPackageSource(it, PackageScope.Project) } +
            user.map { ScopedPackageSource(it, PackageScope.User) }
        val result = mutableListOf<ScopedPackageSource>()
        val seen = mutableMapOf<String, Int>()
        for (entry in collected) {
            val source = sourceText(entry.pkg) ?: continue
            val identity = identity(source, entry.scope)
            val index = seen[identity]
            if (index == null) {
                seen[identity] = result.size
                result.add(entry)
                continue
            }
            val existing = result[index]
            if (existing.scope == PackageScope.Project && entry.scope == PackageScope.User) {
                if (isAutoloadDelta(existing.pkg)) result.add(entry)
            } else if (entry.scope == PackageScope.Project) {
                result[index] = entry
            }
        }
        return result
    }

    fun listConfigured(user: List<JsonElement>, project: List<JsonElement>): List<ConfiguredPackageRef> =
        user.mapNotNull { configuredRef(it, PackageScope.User) } +
            project.mapNotNull { configuredRef(it, PackageScope.Project) }

    fun updateSources(
        user: List<JsonElement>,
        project: List<JsonElement>,
        source: String? = null,
    ): List<PackageUpdateSource> {
        val identity = source?.let { identity(it) }
        val userEntries = user.map { ScopedPackageSource(it, PackageScope.User) }
        val selected = mutableListOf<PackageUpdateSource>()
        var matched = false
        for (pkg in user) {
            val sourceStr = sourceText(pkg) ?: continue
            if (identity != null && identity(sourceStr, PackageScope.User) != identity) continue
            matched = true
            selected.add(PackageUpdateSource(sourceStr, PackageScope.User))
        }
        for (pkg in project) {
            val sourceStr = sourceText(pkg) ?: continue
            if (identity != null && identity(sourceStr, PackageScope.Project) != identity) continue
            matched = true
            if (autoloadDeltaBase(pkg, PackageScope.Project, userEntries) != null) continue
            selected.add(PackageUpdateSource(sourceStr, PackageScope.Project))
        }
        if (source != null && !matched) {
            throw IllegalArgumentException(noMatchingPackageMessage(source, user + project))
        }
        return selected
    }

    fun updatableSources(
        user: List<JsonElement>,
        project: List<JsonElement>,
        source: String? = null,
    ): List<PackageUpdateSource> = updateSources(user, project, source).filter { entry ->
        when (val parsed = parsePackageSource(entry.source, semver)) {
            is NpmPackageSource -> !parsed.pinned
            is GitPackageSource -> true
            is LocalPackageSource -> false
        }
    }

    fun checkSources(project: List<JsonElement>, user: List<JsonElement>): List<PackageCheckSource> {
        val merged = mergeConfigured(project, user)
        return merged.mapNotNull { entry ->
            if (autoloadDeltaBase(entry.pkg, entry.scope, merged) != null) return@mapNotNull null
            val source = sourceText(entry.pkg) ?: return@mapNotNull null
            when (val parsed = parsePackageSource(source, semver)) {
                is LocalPackageSource -> null
                is NpmPackageSource -> if (parsed.pinned) null else PackageCheckSource(
                    source, parsed.name, "npm", entry.scope,
                )
                is GitPackageSource -> if (parsed.pinned) null else PackageCheckSource(
                    source, "${parsed.host}/${parsed.path}", "git", entry.scope,
                )
            }
        }
    }

    fun identity(source: String, scope: PackageScope? = null): String {
        val baseDir = if (scope == null) cwd else baseDir(scope)
        return packageSourceIdentity(source, { path -> comparisonKey(resolvePath(path, baseDir)) }, semver)
    }

    fun autoloadDeltaBase(
        pkg: JsonElement,
        scope: PackageScope,
        sources: List<ScopedPackageSource>,
    ): PackageUpdateSource? {
        if (scope != PackageScope.Project || !isAutoloadDelta(pkg)) return null
        val source = sourceText(pkg) ?: return null
        val identity = identity(source, scope)
        val userEntry = sources.firstOrNull { entry ->
            entry.scope == PackageScope.User &&
                sourceText(entry.pkg)?.let { identity(it, PackageScope.User) } == identity
        } ?: return null
        return PackageUpdateSource(sourceText(userEntry.pkg) ?: return null, PackageScope.User)
    }

    private fun configuredRef(pkg: JsonElement, scope: PackageScope): ConfiguredPackageRef? {
        val source = sourceText(pkg) ?: return null
        return ConfiguredPackageRef(source, scope, pkg is JsonObject)
    }

    private fun sourcesMatch(existing: JsonElement, inputSource: String, scope: PackageScope): Boolean {
        val existingSource = sourceText(existing) ?: return false
        return identity(existingSource, scope) == identity(inputSource)
    }

    private fun normalizeForSettings(source: String, scope: PackageScope): String {
        val parsed = parsePackageSource(source, semver)
        if (parsed !is LocalPackageSource) return source
        val resolved = resolvePath(parsed.path, cwd)
        return relativePath(baseDir(scope), resolved).ifEmpty { "." }
    }

    private fun baseDir(scope: PackageScope): String =
        if (scope == PackageScope.Project) projectBaseDir else agentDir

    private fun noMatchingPackageMessage(source: String, configured: List<JsonElement>): String {
        val suggestion = suggestedConfiguredSource(source, configured)
        return if (suggestion == null) {
            "No matching package found for $source"
        } else {
            "No matching package found for $source. Did you mean $suggestion?"
        }
    }

    private fun suggestedConfiguredSource(source: String, configured: List<JsonElement>): String? {
        val trimmed = source.trim()
        val suggestions = linkedSetOf<String>()
        for (pkg in configured) {
            val sourceStr = sourceText(pkg) ?: continue
            when (val parsed = parsePackageSource(sourceStr, semver)) {
                is NpmPackageSource -> if (trimmed == parsed.name || trimmed == parsed.spec) suggestions.add(sourceStr)
                is GitPackageSource -> {
                    val shorthand = "${parsed.host}/${parsed.path}"
                    val withRef = parsed.ref?.let { "$shorthand@$it" }
                    if (trimmed == shorthand || (withRef != null && trimmed == withRef)) suggestions.add(sourceStr)
                }
                is LocalPackageSource -> Unit
            }
        }
        return suggestions.firstOrNull()
    }
}

internal fun sourceText(pkg: JsonElement): String? = when (pkg) {
    is JsonPrimitive -> pkg.takeIf { it.isString }?.content
    is JsonObject -> (pkg["source"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    else -> null
}

internal fun isAutoloadDelta(pkg: JsonElement): Boolean {
    val autoload = (pkg as? JsonObject)?.get("autoload") as? JsonPrimitive ?: return false
    return autoload.booleanOrNull == false
}

private fun replaceSource(existing: JsonElement, source: String): JsonElement = when (existing) {
    is JsonObject -> JsonObject(existing + ("source" to JsonPrimitive(source)))
    else -> JsonPrimitive(source)
}
