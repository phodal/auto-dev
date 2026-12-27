package cc.unitmesh.autodev.coding.models

/** Path glob matching for model selectors, where only a whole ** segment crosses slashes. */
internal class ModelGlob(pattern: String) {
    private val comment = pattern.startsWith('#')
    private val negations = pattern.takeWhile { it == '!' }.length
    private val segments = pattern.drop(negations).split(Regex("/+")).map(::Segment)

    fun matches(value: String): Boolean {
        if (comment) return false
        val path = value.split(Regex("/+"))
        var reachable = BooleanArray(path.size + 1).also { it[0] = true }
        for (segment in segments) {
            val next = BooleanArray(path.size + 1)
            if (segment.globstar) {
                for (i in reachable.indices) {
                    if (reachable[i]) next[i] = true
                    if (i < path.size && next[i] && !path[i].startsWith('.')) next[i + 1] = true
                }
            } else {
                for (i in path.indices) {
                    if (reachable[i] && segment.matches(path[i])) next[i + 1] = true
                }
            }
            reachable = next
        }
        return reachable.last() != (negations % 2 == 1)
    }

    private class Segment(pattern: String) {
        val globstar = pattern == "**"
        private val explicitlyDotted = pattern.startsWith('.') || pattern.startsWith("\\.")
        private val matcher = Regex(toRegex(pattern), RegexOption.IGNORE_CASE)

        fun matches(text: String): Boolean = (explicitlyDotted || !text.startsWith('.')) && matcher.matches(text)

        companion object {
            private fun toRegex(pattern: String): String = buildString {
                var i = 0
                while (i < pattern.length) {
                    val char = pattern[i++]
                    when (char) {
                        '*' -> append(".*")
                        '?' -> append('.')
                        '\\' -> append(Regex.escape(if (i < pattern.length) pattern[i++].toString() else "\\"))
                        '[' -> {
                            val start = i
                            val negated = pattern.getOrNull(i) == '!' || pattern.getOrNull(i) == '^'
                            val first = if (negated) i + 1 else i
                            val end = pattern.indexOf(']', first + 1)
                            val characterClass = if (end < 0) null else {
                                val body = pattern.substring(first, end)
                                    .replace("\\", "\\\\").replace("[", "\\[").replace("]", "\\]")
                                val expression = "[" + (if (negated) "^" else "") + body + "]"
                                runCatching { Regex(expression) }.getOrNull()?.let { expression }
                            }
                            if (characterClass != null) {
                                append(characterClass)
                                i = end + 1
                            } else {
                                append(Regex.escape("["))
                                i = start
                            }
                        }
                        else -> append(Regex.escape(char.toString()))
                    }
                }
            }
        }
    }
}
