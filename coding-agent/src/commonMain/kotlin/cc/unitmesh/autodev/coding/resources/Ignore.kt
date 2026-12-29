package cc.unitmesh.autodev.coding.resources

internal class IgnoreRule(
    val exclude: Boolean,
    private val directoriesOnly: Boolean,
    private val basenameOnly: Boolean,
    private val pattern: Regex,
) {
    fun matches(path: String, directory: Boolean): Boolean =
        (!directoriesOnly || directory) && pattern.matches(if (basenameOnly) path.substringAfterLast('/') else path)
}

// Match slash-separated paths relative to the scan root. Pruned parents are never visited.
internal fun ignoreRule(prefix: String, line: String): IgnoreRule? {
    if (line.isBlank() || line.trimStart().startsWith('#')) return null
    val negated = line.startsWith('!')
    val raw = line.removePrefix("!").removePrefix("/").trimEnd()
    val glob = raw.removeSuffix("/")
    if (glob.isEmpty()) return null
    val pattern = buildString {
        append(Regex.escape(prefix))
        var i = 0
        while (i < glob.length) {
            val c = glob[i++]
            when {
                c == '\\' && i < glob.length -> append(Regex.escape(glob[i++].toString()))
                c == '?' -> append("[^/]")
                c == '*' -> {
                    val start = i - 1
                    while (glob.getOrNull(i) == '*') i++
                    val recursive = i - start == 2 && (start == 0 || glob[start - 1] == '/')
                    when {
                        recursive && i == glob.length -> append(".*")
                        recursive && glob[i] == '/' -> {
                            append("(?:[^/]+/)*")
                            i++
                        }
                        else -> append("[^/]*")
                    }
                }
                c == '[' && glob.indexOf(']', i) > i -> {
                    val end = glob.indexOf(']', i)
                    val chars = glob.substring(i, end)
                    if (chars.removePrefix("!").matches(Regex("[a-zA-Z0-9_-]+"))) {
                        append(if (chars.startsWith('!')) "[^" else "[")
                        append(chars.removePrefix("!")).append(']')
                    } else append(Regex.escape("[" + chars + "]"))
                    i = end + 1
                }
                else -> append(Regex.escape(c.toString()))
            }
        }
    }
    val regex = attempt({ return null }) { Regex(pattern, RegexOption.IGNORE_CASE) }
    return IgnoreRule(!negated, raw.endsWith('/'), prefix.isEmpty() && '/' !in glob, regex)
}

// Nested ignore files contribute prefixed rules; later matches win, including un-ignore.
internal class IgnoreRules {
    private val rules = mutableListOf<IgnoreRule>()

    fun add(prefix: String, lines: Iterable<String>) {
        for (line in lines) ignoreRule(prefix, line)?.let(rules::add)
    }

    fun ignores(path: String, directory: Boolean): Boolean {
        val relative = path.trimEnd('/')
        if (relative.isEmpty()) return false
        return rules.lastOrNull { it.matches(relative, directory) }?.exclude == true
    }
}
