package cc.unitmesh.autodev.coding.resources

import kotlin.coroutines.cancellation.CancellationException
import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** The two hosts share the staging names and takeover protocol inside trust.json.lock. */
object ProjectTrustStage {
    const val RESERVATION = ".autodev-trust-claim"
    const val RESERVATION_ATTEMPTS = 8
    const val RELEASE_ATTEMPTS = 8
    const val RELEASE_DELAY_MS = 3
    private val name = Regex("""\.autodev-trust-[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}\.part""")

    fun createName(): String = ".autodev-trust-${Uuid.random()}.part"

    fun matches(fileName: String): Boolean = name.matches(fileName)

    fun canReclaim(fileName: String, size: Long): Boolean =
        matches(fileName) || (fileName == RESERVATION && size == 0L)
}

data class ProjectTrustStoreEntry(val path: String, val decision: Boolean)

data class ProjectTrustUpdate(val path: String, val decision: Boolean?)

data class ProjectTrustOption(
    val label: String,
    val trusted: Boolean,
    val updates: List<ProjectTrustUpdate>,
    val savedPath: String? = null,
)

private val trustRequiringConfigResources = listOf(
    "settings.json", "mcp.json", "extensions", "skills", "prompts", "themes", "SYSTEM.md", "APPEND_SYSTEM.md",
)

/** Decode a trust.json object. Missing files are handled by the host as a null payload. */
fun decodeProjectTrustStore(raw: String, source: String = "trust.json"): Map<String, Boolean?> {
    val parsed = try {
        Json.parseToJsonElement(raw.removePrefix("\uFEFF"))
    } catch (e: Exception) {
        throw IllegalArgumentException("Failed to read trust store $source: ${e.message}")
    }
    val obj = parsed as? JsonObject
        ?: throw IllegalArgumentException("Invalid trust store $source: expected an object")
    val data = linkedMapOf<String, Boolean?>()
    for ((key, value) in obj) {
        data[key] = when (value) {
            JsonNull -> null
            is JsonPrimitive -> {
                if (value.isString) invalidTrustValue(source, key)
                value.booleanOrNull ?: invalidTrustValue(source, key)
            }
            else -> invalidTrustValue(source, key)
        }
    }
    return data
}

/** Encode trust.json with sorted keys, two-space indent, and a trailing newline. */
fun encodeProjectTrustStore(data: Map<String, Boolean?>): String {
    val keys = data.keys.sorted()
    if (keys.isEmpty()) return "{}\n"
    return keys.joinToString(separator = ",\n", prefix = "{\n", postfix = "\n}\n") { key ->
        val value = when (data[key]) {
            true -> "true"
            false -> "false"
            null -> "null"
        }
        "  ${JsonPrimitive(key)}: $value"
    }
}

private fun invalidTrustValue(source: String, key: String): Nothing =
    throw IllegalArgumentException("Invalid trust store $source: value for \"$key\" must be true, false, or null")

/**
 * Shared project-trust decisions. Path comparison and resource probes are injected.
 * This type never reads or writes the trust file.
 */
class ProjectTrust(
    private val fs: ProjectContextFs,
    private val paths: ProjectContextPaths,
    private val homeDir: String? = null,
    private val configDirName: String = ".pi",
) {
    fun normalizeTrustPath(cwd: String): String = canonicalize(cwd)

    fun getProjectTrustParentPath(cwd: String): String? {
        val trustPath = normalizeTrustPath(cwd)
        val parentDir = paths.dirname(trustPath)
        return if (parentDir == trustPath) null else parentDir
    }

    fun getProjectTrustOptions(cwd: String, includeSessionOnly: Boolean = false): List<ProjectTrustOption> {
        val trustPath = normalizeTrustPath(cwd)
        val options = mutableListOf(
            ProjectTrustOption("Trust", true, listOf(ProjectTrustUpdate(trustPath, true)), trustPath),
        )
        val parentPath = getProjectTrustParentPath(cwd)
        if (parentPath != null) {
            options.add(
                ProjectTrustOption(
                    "Trust parent folder ($parentPath)",
                    true,
                    listOf(ProjectTrustUpdate(parentPath, true), ProjectTrustUpdate(trustPath, null)),
                    parentPath,
                ),
            )
        }
        if (includeSessionOnly) {
            options.add(ProjectTrustOption("Trust (this session only)", true, emptyList()))
        }
        options.add(
            ProjectTrustOption("Do not trust", false, listOf(ProjectTrustUpdate(trustPath, false)), trustPath),
        )
        if (includeSessionOnly) {
            options.add(ProjectTrustOption("Do not trust (this session only)", false, emptyList()))
        }
        return options
    }

    /**
     * True when cwd has project-local resources gated by trust: entries under
     * cwd config dir, or .agents/skills in cwd or an ancestor. The user
     * ~/.agents/skills directory is ignored, including a Windows case mismatch.
     * Probe failures count as present so authorization cannot widen.
     */
    fun hasTrustRequiringProjectResources(cwd: String): Boolean {
        val userSkills = homeDir?.takeIf { it.isNotEmpty() }?.let {
            paths.join(paths.join(canonicalize(it), ".agents"), "skills")
        }
        var currentDir = canonicalize(cwd)
        val configDir = paths.join(currentDir, configDirName)
        if (trustRequiringConfigResources.any { present(paths.join(configDir, it)) }) return true
        while (true) {
            val skillsDir = paths.join(paths.join(currentDir, ".agents"), "skills")
            if ((userSkills == null || !pathsEqual(skillsDir, userSkills)) && present(skillsDir)) return true
            val parentDir = paths.dirname(currentDir)
            if (parentDir == currentDir) return false
            currentDir = parentDir
        }
    }

    fun findNearestTrustEntry(data: Map<String, Boolean?>, cwd: String): ProjectTrustStoreEntry? {
        var currentDir = normalizeTrustPath(cwd)
        while (true) {
            val keys = data.keys.filter { pathsEqual(it, currentDir) }
            // Conflicting case variants deny. A stored null does not block parent lookup.
            if (keys.any { data[it] == false }) {
                return ProjectTrustStoreEntry(keys.first { data[it] == false }, false)
            }
            val trusted = keys.firstOrNull { data[it] == true }
            if (trusted != null) return ProjectTrustStoreEntry(trusted, true)
            val parentDir = paths.dirname(currentDir)
            if (parentDir == currentDir) return null
            currentDir = parentDir
        }
    }

    fun applyTrustUpdates(
        data: Map<String, Boolean?>,
        updates: List<ProjectTrustUpdate>,
    ): Map<String, Boolean?> {
        val next = data.toMutableMap()
        for ((path, decision) in updates) {
            val key = normalizeTrustPath(path)
            next.keys.filter { pathsEqual(it, key) }.forEach { next.remove(it) }
            if (decision != null) next[key] = decision
        }
        return next
    }

    private fun canonicalize(path: String): String {
        val resolved = paths.resolve(path)
        return try {
            fs.realpath(resolved)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            resolved
        }
    }

    private fun comparisonKey(path: String): String {
        val resolved = paths.resolve(path)
        return if (paths.windows) resolved.lowercase() else resolved
    }

    private fun pathsEqual(left: String, right: String): Boolean = comparisonKey(left) == comparisonKey(right)

    private fun present(path: String): Boolean = try {
        fs.exists(path)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        true
    }
}

/** In-memory trust store. Hosts own trust.json I/O, locking, and persistence. */
class ProjectTrustStore(private val trust: ProjectTrust) {
    private val data = linkedMapOf<String, Boolean?>()

    fun load(raw: String?, source: String = "trust.json") {
        val next = if (raw == null) emptyMap() else decodeProjectTrustStore(raw, source)
        data.clear()
        data.putAll(next)
    }

    fun snapshot(): Map<String, Boolean?> = data.toMap()

    fun encode(): String = encodeProjectTrustStore(data)

    fun get(cwd: String): Boolean? = getEntry(cwd)?.decision

    fun getEntry(cwd: String): ProjectTrustStoreEntry? = trust.findNearestTrustEntry(data, cwd)

    fun set(cwd: String, decision: Boolean?) {
        setMany(listOf(ProjectTrustUpdate(cwd, decision)))
    }

    fun setMany(decisions: List<ProjectTrustUpdate>) {
        val next = trust.applyTrustUpdates(data, decisions)
        data.clear()
        data.putAll(next)
    }
}
