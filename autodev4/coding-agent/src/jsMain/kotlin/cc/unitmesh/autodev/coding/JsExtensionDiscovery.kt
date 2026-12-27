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

    private fun discoverInDir(dir: String): List<String> {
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

    private fun resolveEntries(dir: String): List<String>? {
        val packageJson = join(dir, "package.json")
        if (exists(packageJson) && isFile(packageJson)) {
            val declared = readManifestExtensions(packageJson)
            if (!declared.isNullOrEmpty()) {
                val entries = mutableListOf<String>()
                for (item in declared) {
                    val resolved = resolve(dir, item)
                    if (!within(dir, resolved)) continue
                    if (!exists(resolved)) continue
                    val real = realpath(resolved)
                    if (!within(realpath(dir), real) && real != resolved) continue
                    entries.add(resolved)
                }
                if (entries.isNotEmpty()) return entries
            }
        }
        val indexTs = join(dir, "index.ts")
        val indexJs = join(dir, "index.js")
        val indexMjs = join(dir, "index.mjs")
        if (exists(indexTs) && isFile(indexTs)) return listOf(indexTs)
        if (exists(indexJs) && isFile(indexJs)) return listOf(indexJs)
        if (exists(indexMjs) && isFile(indexMjs)) return listOf(indexMjs)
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

    private fun listed(dir: String): List<String> =
        fs.readdirSync(dir).unsafeCast<Array<String>>().toList().sorted()

    private fun exists(value: String): Boolean = fs.existsSync(value) as Boolean

    private fun isFile(value: String): Boolean = try {
        fs.statSync(value).isFile() as Boolean
    } catch (_: dynamic) {
        false
    }

    private fun isDirectory(value: String): Boolean = try {
        fs.statSync(value).isDirectory() as Boolean
    } catch (_: dynamic) {
        false
    }

    private fun isSymbolicLink(value: String): Boolean = try {
        fs.lstatSync(value).isSymbolicLink() as Boolean
    } catch (_: dynamic) {
        false
    }

    private fun read(value: String): String = fs.readFileSync(value, "utf8") as String

    private fun realpath(value: String): String = try {
        fs.realpathSync(value) as String
    } catch (_: dynamic) {
        value
    }

    private fun join(base: String, first: String, second: String): String =
        path.join(base, first, second) as String

    private fun join(base: String, name: String): String = path.join(base, name) as String

    private fun resolve(base: String, value: String): String =
        if (base.isEmpty()) path.resolve(value) as String else path.resolve(base, value) as String

    private fun within(parent: String, child: String): Boolean {
        val root = comparison(resolve("", parent))
        val target = comparison(resolve("", child))
        if (target == root) return true
        val separator = path.sep as String
        val prefix = if (root.endsWith(separator)) root else root + separator
        return target.startsWith(prefix)
    }

    private fun comparison(value: String): String = if (windows) value.lowercase() else value

    private fun pathKey(value: String): String = comparison(realpath(resolve("", value)))
}
