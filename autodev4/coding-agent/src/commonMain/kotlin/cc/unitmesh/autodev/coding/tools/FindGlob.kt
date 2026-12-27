package cc.unitmesh.autodev.coding.tools

/** Matches slash-separated results. The root is candidate text, never part of a relative glob. */
class FindGlob(pattern: String, root: String, windows: Boolean = false) {
    private fun String.slashes(windows: Boolean) = if (windows) replace('\\', '/') else this

    private val glob = pattern.slashes(windows).replaceFirst(Regex("^(?:\\./)+"), "")
    init {
        checkGlob(glob, windows)
    }
    private val basename = '/' !in glob
    private val absolute = glob.startsWith('/') || (windows && glob.getOrNull(1) == ':' && glob.getOrNull(2) == '/')
    private val prefix = if (absolute) root.slashes(windows).trimEnd('/') + "/" else ""
    private val ignoreCase = glob == glob.lowercase()
    private val parts = glob.split('/').map { if (it == "**") null else compileName(it, ignoreCase) }

    fun matches(file: String): Boolean {
        if (basename) return parts.single()?.invoke(file.substringAfterLast('/')) ?: true
        val names = (prefix + file).split('/')
        // A trailing /** requires at least one descendant.
        val count = if (parts.last() == null) names.size - 1 else names.size
        return parts.match(count) { accepts, i -> accepts(names[i]) }
    }
}

// A null token consumes any number of characters (*) or whole directories (**).
// Only the most recent star needs to be retried, even for long runs of wildcards.
private inline fun <T : Any> List<T?>.match(length: Int, accepts: (T, Int) -> Boolean): Boolean {
    var token = 0
    var input = 0
    var star = -1
    var retry = 0
    while (input < length) {
        val item = getOrNull(token)
        when {
            item == null && token < size -> {
                star = token++
                retry = input
            }
            item != null && accepts(item, input) -> {
                token++
                input++
            }
            star >= 0 -> {
                token = star + 1
                input = ++retry
            }
            else -> return false
        }
    }
    while (token < size && this[token] == null) token++
    return token == size
}

// Reject the same parse failures fd reports, without spawning a shell or fd.
private fun checkGlob(pattern: String, windows: Boolean) {
    var i = 0
    var braces = 0
    fun fail(reason: String): Nothing = error("error parsing glob '$pattern': $reason")
    while (i < pattern.length) {
        when (pattern[i++]) {
            '\\' -> if (!windows) {
                if (i >= pattern.length) fail("dangling '\\'")
                i++
            }
            '[' -> {
                if (i < pattern.length && pattern[i] in "!^") i++
                // A ']' immediately after '[' or '[!' is a literal, so '[]' is still unclosed.
                if (i < pattern.length && pattern[i] == ']') i++
                val end = pattern.indexOf(']', i)
                if (end < 0) fail("unclosed character class; missing ']'")
                i = end + 1
            }
            '{' -> braces++
            '}' -> {
                if (braces == 0) fail("unopened alternate group; missing '{'")
                braces--
            }
        }
    }
    if (braces > 0) fail("unclosed alternate group; missing '}'")
}

private typealias CharacterTest = (Char) -> Boolean

private fun characterClass(body: String, ignoreCase: Boolean): CharacterTest {
    val negate = body.length > 1 && body.first() in "!^"
    val ranges = mutableListOf<CharRange>()
    var i = if (negate) 1 else 0
    while (i < body.length) {
        val start = body[i++]
        if (i + 1 < body.length && body[i] == '-') {
            ranges.add(start..body[i + 1])
            i += 2
        } else ranges.add(start..start)
    }
    return { ch ->
        val value = if (ignoreCase) ch.lowercaseChar() else ch
        ranges.any { value in it } != negate
    }
}

private fun compileName(part: String, ignoreCase: Boolean, budget: Int = 256): (String) -> Boolean {
    if (part.none { it in "*?[{\\" }) return { it.equals(part, ignoreCase) }
    val tokens = mutableListOf<CharacterTest?>()
    var i = 0
    while (i < part.length) {
        val c = part[i++]
        when {
            c == '*' -> tokens.add(null)
            c == '?' -> tokens.add { true }
            c == '[' && part.indexOf(']', i) > i -> {
                val end = part.indexOf(']', i)
                tokens.add(characterClass(part.substring(i, end), ignoreCase))
                i = end + 1
            }
            c == '{' && part.indexOf('}', i) > i -> {
                val end = part.indexOf('}', i)
                val choices = part.substring(i, end).split(',')
                if (choices.size > 1) {
                    // Bound the product of repeated brace groups before expanding them.
                    require(choices.size <= budget) { "Too many glob alternatives in one path segment" }
                    val alternatives = choices.map {
                        compileName(part.take(i - 1) + it + part.drop(end + 1), ignoreCase, budget / choices.size)
                    }
                    return { name -> alternatives.any { it(name) } }
                }
                tokens.add { it == c }
            }
            else -> {
                val literal = if (c == '\\' && i < part.length) part[i++] else c
                tokens.add { it.equals(literal, ignoreCase) }
            }
        }
    }
    return { name -> tokens.match(name.length) { accepts, index -> accepts(name[index]) } }
}
