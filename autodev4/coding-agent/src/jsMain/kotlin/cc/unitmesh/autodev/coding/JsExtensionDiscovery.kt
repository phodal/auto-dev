@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

private const val CONFIG_DIR = ".pi"

private fun isArray(value: dynamic): Boolean = js("Array").isArray(value) == true

private fun strings(value: dynamic): List<String> {
    if (value == null) return emptyList()
    require(isArray(value)) { "Expected an array of extension paths" }
    return List(value.length as Int) { index ->
        val item = value[index] as? String
        require(!item.isNullOrEmpty()) { "Expected a non-empty extension path" }
        item
    }
}

private fun stripBom(text: String): String =
    if (text.isNotEmpty() && text[0] == '\uFEFF') text.substring(1) else text

private fun localPath(path: String): Boolean {
    val trimmed = path.trim()
    if (trimmed.isEmpty() || trimmed.any { it.code < 32 }) return false
    if (trimmed.startsWith("\\\\") || trimmed.startsWith("//")) return false
    if (trimmed.length >= 2 && trimmed[1] == ':' && trimmed[0].isLetter()) return true
    if (trimmed.contains("://") || trimmed.startsWith("file:", ignoreCase = true)) return false
    val lower = trimmed.lowercase()
    return listOf("npm:", "git:", "github:", "http:", "https:", "ssh:", "builtin:").none { lower.startsWith(it) }
}

/**
 * Directory listing, Pi manifest priority, sort and realpath dedup for trusted
 * local extensions. The host supplies filesystem access. Loading stays outside.
 */
@JsExport
class JsExtensionDiscovery(private val host: dynamic) {
    private val fs: dynamic = host.fs
    private val path: dynamic = host.path
    private val windows: Boolean = host.platform == "win32"

    fun discoverPaths(paths: dynamic, cwd: String, agentDir: String): Array<String> {
        require(cwd.isNotEmpty()) { "cwd is required" }
        require(agentDir.isNotEmpty()) { "agentDir is required" }
        val resolvedCwd = resolve("", cwd)
        val resolvedAgent = resolve("", agentDir)
        val seen = mutableSetOf<String>()
        val all = mutableListOf<String>()
        fun add(items: List<String>) {
            for (item in items) {
                val key = pathKey(item)
                if (seen.add(key)) all.add(item)
            }
        }
        add(discoverInDir(join(resolvedCwd, CONFIG_DIR, "extensions")))
        add(discoverInDir(join(resolvedAgent, "extensions")))
        for (configured in strings(paths)) {
            require(localPath(configured)) { "Expected a local extension path: $configured" }
            val resolved = resolve(resolvedCwd, configured)
            if (isDirectory(resolved)) {
                val entries = resolveEntries(resolved)
                if (entries != null) add(entries) else add(discoverInDir(resolved))
            } else {
                add(listOf(resolved))
            }
        }
        return all.toTypedArray()
    }

    fun explicitFilePaths(paths: dynamic, cwd: String): Array<String> {
        require(cwd.isNotEmpty()) { "cwd is required" }
        return strings(paths).map { configured ->
            require(localPath(configured)) { "Expected a local extension path: $configured" }
            configured
        }.toTypedArray()
    }

    internal fun discoverInDir(dir: String): List<String> {
        if (!exists(dir) || !isDirectory(dir)) return emptyList()
        val discovered = mutableListOf<String>()
        val names = try {
            listed(dir)
        } catch (_: dynamic) {
            return emptyList()
        }
        for (name in names) {
            val entry = join(dir, name)
            val link = isSymbolicLink(entry)
            if ((isFile(entry) || link) && isExtensionFile(name)) {
                discovered.add(entry)
                continue
            }
            if (isDirectory(entry) || link) {
                val entries = resolveEntries(entry)
                if (entries != null) discovered.addAll(entries)
            }
        }
        return discovered
    }

    internal fun resolveEntries(dir: String): List<String>? {
        val packageJson = join(dir, "package.json")
        if (exists(packageJson) && isFile(packageJson)) {
            val declared = readManifestExtensions(packageJson)
            if (!declared.isNullOrEmpty()) {
                val entries = boundedManifestEntries(dir, declared)
                if (entries.isNotEmpty()) return entries
            }
        }
        boundedIndex(dir, "index.ts")?.let { return listOf(it) }
        boundedIndex(dir, "index.js")?.let { return listOf(it) }
        boundedIndex(dir, "index.mjs")?.let { return listOf(it) }
        return null
    }

    private fun readManifestExtensions(packageJsonPath: String): List<String>? {
        val parsed = try {
            JSON.parse<dynamic>(stripBom(read(packageJsonPath)))
        } catch (_: dynamic) {
            return null
        }
        if (parsed == null || jsTypeOf(parsed) != "object" || isArray(parsed)) return null
        val pi = parsed.pi
        if (pi == null || jsTypeOf(pi) != "object" || isArray(pi)) return null
        val entries = pi.extensions
        if (entries == null || !isArray(entries)) return null
        val declared = mutableListOf<String>()
        val length = entries.length as Int
        for (index in 0 until length) {
            val item = entries[index]
            if (item !is String) return null
            declared.add(item)
        }
        return declared
    }

    private fun isExtensionFile(name: String): Boolean =
        name.endsWith(".ts") || name.endsWith(".js") || name.endsWith(".mjs")

    internal fun listed(dir: String): List<String> =
        fs.readdirSync(dir).unsafeCast<Array<String>>().toList().sorted()

    internal fun exists(value: String): Boolean = fs.existsSync(value) as Boolean

    internal fun isFile(value: String): Boolean = try {
        fs.statSync(value).isFile() as Boolean
    } catch (_: dynamic) {
        false
    }

    internal fun isDirectory(value: String): Boolean = try {
        fs.statSync(value).isDirectory() as Boolean
    } catch (_: dynamic) {
        false
    }

    internal fun isSymbolicLink(value: String): Boolean = try {
        fs.lstatSync(value).isSymbolicLink() as Boolean
    } catch (_: dynamic) {
        false
    }

    internal fun read(value: String): String = fs.readFileSync(value, "utf8") as String

    internal fun realpath(value: String): String = try {
        fs.realpathSync(value) as String
    } catch (_: dynamic) {
        value
    }

    internal fun join(base: String, first: String, second: String): String =
        path.join(base, first, second) as String

    internal fun join(base: String, name: String): String = path.join(base, name) as String

    internal fun resolve(base: String, value: String): String =
        if (base.isEmpty()) path.resolve(value) as String else path.resolve(base, value) as String

    internal fun within(parent: String, child: String): Boolean {
        val root = comparison(resolve("", parent))
        val target = comparison(resolve("", child))
        if (target == root) return true
        val separator = path.sep as String
        val prefix = if (root.endsWith(separator)) root else root + separator
        return target.startsWith(prefix)
    }

    // Bound by canonical paths so a symlink root stays usable while escapes leave the tree.
    internal fun insideRoot(root: String, candidate: String): Boolean =
        within(realpath(resolve("", root)), realpath(resolve("", candidate)))

    internal fun comparison(value: String): String = if (windows) value.lowercase() else value

    internal fun pathKey(value: String): String = comparison(realpath(resolve("", value)))

    internal fun dirname(value: String): String = path.dirname(value) as String

    internal fun relative(from: String, to: String): String = path.relative(from, to) as String

    internal fun separator(): String = path.sep as String

    internal fun basename(value: String): String = path.basename(value) as String

    /**
     * Pi package-manager auto discovery: skip dot names and node_modules, keep
     * top-level .ts/.js, and take index or manifest entries from one subdirectory level.
     */
    internal fun discoveredExtensions(dir: String, ignored: (String, Boolean) -> Boolean): List<String> {
        if (!exists(dir) || !isDirectory(dir)) return emptyList()
        val rootEntries = packageExtensionEntries(dir)
        if (rootEntries != null) return rootEntries
        val discovered = mutableListOf<String>()
        val names = try {
            listed(dir)
        } catch (_: dynamic) {
            return emptyList()
        }
        for (name in names) {
            if (name.startsWith(".") || name == "node_modules") continue
            val entry = join(dir, name)
            val link = isSymbolicLink(entry)
            val directory = isDirectory(entry) || (link && isDirectory(entry))
            val file = isFile(entry)
            val rel = name
            if (ignored(if (directory) "$rel/" else rel, directory)) continue
            if (file && (name.endsWith(".ts") || name.endsWith(".js"))) {
                discovered.add(entry)
            } else if (directory) {
                val entries = packageExtensionEntries(entry)
                if (entries != null) discovered.addAll(entries)
            }
        }
        return discovered
    }

    internal fun packageExtensionEntries(dir: String): List<String>? {
        val packageJson = join(dir, "package.json")
        if (exists(packageJson) && isFile(packageJson)) {
            val declared = readManifestField(packageJson, "extensions")
            if (!declared.isNullOrEmpty()) {
                val entries = boundedManifestEntries(dir, declared)
                if (entries.isNotEmpty()) return entries
            }
        }
        boundedIndex(dir, "index.ts")?.let { return listOf(it) }
        boundedIndex(dir, "index.js")?.let { return listOf(it) }
        return null
    }

    private fun boundedManifestEntries(dir: String, declared: List<String>): List<String> {
        val entries = mutableListOf<String>()
        for (item in declared) {
            val resolved = resolve(dir, item)
            if (!exists(resolved) || !insideRoot(dir, resolved)) continue
            entries.add(resolved)
        }
        return entries
    }

    private fun boundedIndex(dir: String, name: String): String? {
        val path = join(dir, name)
        return if (exists(path) && isFile(path) && insideRoot(dir, path)) path else null
    }

    internal fun readManifestField(packageJsonPath: String, field: String): List<String>? {
        val parsed = try {
            JSON.parse<dynamic>(stripBom(read(packageJsonPath)))
        } catch (_: dynamic) {
            return null
        }
        if (parsed == null || jsTypeOf(parsed) != "object" || isArray(parsed)) return null
        val pi = parsed.pi
        if (pi == null || jsTypeOf(pi) != "object" || isArray(pi)) return null
        val entries = pi[field]
        if (entries == null || !isArray(entries)) return null
        val declared = mutableListOf<String>()
        val length = entries.length as Int
        for (index in 0 until length) {
            val item = entries[index]
            if (item !is String) return null
            declared.add(item)
        }
        return declared
    }

    internal fun manifestChangelog(packageJsonPath: String): String? {
        val parsed = try {
            JSON.parse<dynamic>(stripBom(read(packageJsonPath)))
        } catch (_: dynamic) {
            return null
        }
        if (parsed == null || jsTypeOf(parsed) != "object" || isArray(parsed)) return null
        val pi = parsed.pi
        if (pi == null || jsTypeOf(pi) != "object" || isArray(pi)) return null
        return pi.changelogPath as? String
    }

    internal fun hasManifestResources(packageJsonPath: String): Boolean {
        if (!exists(packageJsonPath) || !isFile(packageJsonPath)) return false
        val parsed = try {
            JSON.parse<dynamic>(stripBom(read(packageJsonPath)))
        } catch (_: dynamic) {
            return false
        }
        if (parsed == null || jsTypeOf(parsed) != "object" || isArray(parsed)) return false
        val pi = parsed.pi
        if (pi == null || jsTypeOf(pi) != "object" || isArray(pi)) return false
        return listOf("extensions", "skills", "prompts", "themes").any { field ->
            readManifestField(packageJsonPath, field) != null
        }
    }
}
