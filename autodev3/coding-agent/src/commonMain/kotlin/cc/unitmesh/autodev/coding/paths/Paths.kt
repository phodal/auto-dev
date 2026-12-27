package cc.unitmesh.autodev.coding.paths

/** Lexical operations for the host's path dialect. */
interface PathDialect {
    val separator: Char
    fun isAbsolute(path: String): Boolean
    fun join(base: String, path: String): String
    fun resolve(base: String, path: String): String
    fun relative(from: String, to: String): String
}

data class PathInputOptions(
    val trim: Boolean = false,
    val expandTilde: Boolean = true,
    val homeDir: String? = null,
)

private val shellDrive = Regex("/(?:mnt/|cygdrive/)?([a-z])(?:/(.*))?", RegexOption.IGNORE_CASE)
private val nonLocalPrefixes = listOf("npm:", "git:", "github:", "http:", "https:", "ssh:", "builtin:")
private val terminalProtocol = Regex("^(https?|mailto|file):", RegexOption.IGNORE_CASE)
private val lineSuffix = Regex("(:[0-9]+(:[0-9]+)?|#L[0-9]+(-L?[0-9]+)?)$")
private fun String.trimPathInput() = trim {
    it in "\t\n\u000B\u000C\r \u00A0\u1680\u2028\u2029\u202F\u205F\u3000\uFEFF" ||
        it in '\u2000'..'\u200A'
}

fun isLocalPath(value: String): Boolean {
    val trimmed = value.trimPathInput()
    return nonLocalPrefixes.none { trimmed.startsWith(it) }
}

fun normalizeWindowsShellPath(path: String): String {
    if ('\\' in path) return path
    val match = shellDrive.matchEntire(path) ?: return path
    return match.groupValues[1].uppercase() + ":\\" + match.groupValues[2].replace('/', '\\')
}

/** Path placement and display rules. Lexical containment is not a workspace authorization check. */
class Paths(
    private val native: PathDialect,
    private val comparison: PathDialect,
    private val windows: Boolean,
    private val cwd: () -> String,
    private val home: () -> String,
    private val fromFileUrl: (String) -> String,
) {
    fun normalize(input: String, options: PathInputOptions = PathInputOptions()): String {
        val value = if (options.trim) input.trimPathInput() else input
        val path = if (windows) normalizeWindowsShellPath(value) else value
        if (options.expandTilde) {
            if (path == "~") return options.homeDir ?: home()
            if (path.startsWith("~/") || (windows && path.startsWith("~\\"))) {
                return native.join(options.homeDir ?: home(), path.substring(2))
            }
        }
        return if (path.startsWith("file://")) fromFileUrl(path) else path
    }

    fun resolve(input: String, base: String = cwd(), options: PathInputOptions = PathInputOptions()): String {
        val path = normalize(input, options)
        val normalizedBase = normalize(base)
        return native.resolve(if (native.isAbsolute(path)) "" else normalizedBase, path)
    }

    fun comparisonKey(path: String): String {
        val resolved = comparison.resolve("", path)
        return if (windows) resolved.lowercase() else resolved
    }

    fun equal(left: String, right: String): Boolean = comparisonKey(left) == comparisonKey(right)

    fun within(parent: String, child: String): Boolean {
        val root = comparisonKey(parent)
        val target = comparisonKey(child)
        val separator = comparison.separator
        return target == root || target.startsWith(if (root.endsWith(separator)) root else root + separator)
    }

    fun shortenHome(path: String, homeDir: String = home()): String {
        if (homeDir.isEmpty() || !comparison.isAbsolute(path) || !within(homeDir, path)) return path
        val relative = comparison.relative(homeDir, path)
        return if (relative.isEmpty()) "~" else "~${comparison.separator}$relative"
    }

    fun cwdRelative(path: String, cwd: String): String? {
        val base = resolve(cwd)
        val relative = native.relative(base, resolve(path, base))
        if (relative == ".." || relative.startsWith("..${native.separator}") || native.isAbsolute(relative)) return null
        return relative.ifEmpty { "." }
    }

    fun format(path: String, cwd: String): String {
        val absolute = resolve(path, cwd)
        return (cwdRelative(absolute, cwd) ?: absolute).replace(native.separator, '/')
    }

    fun linkUrl(href: String, cwd: String, exists: (String) -> Boolean, toFileUrl: (String) -> String): String? {
        if (terminalProtocol.containsMatchIn(href)) return href
        val path = href.replace(lineSuffix, "")
        if (path.isEmpty()) return null
        val absolute = resolve(path, cwd)
        return if (exists(absolute)) toFileUrl(absolute) else null
    }
}
