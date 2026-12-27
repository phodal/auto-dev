package cc.unitmesh.autodev.coding.paths

/** Pure POSIX placement for hosts that supply their working directory. */
class PosixPathDialect(private val cwd: () -> String) : PathDialect {
    override val separator = '/'
    override fun isAbsolute(path: String): Boolean = path.startsWith('/')

    override fun join(base: String, path: String): String =
        normalize(concatenate(base, path), keepTrailingSlash = true)

    override fun resolve(base: String, path: String): String {
        if (isAbsolute(path)) return normalize(path)
        val combined = concatenate(base, path)
        return normalize(if (isAbsolute(combined)) combined else concatenate(cwd(), combined))
    }

    override fun relative(from: String, to: String): String {
        val base = resolve("", from).split('/').filter { it.isNotEmpty() }
        val target = resolve("", to).split('/').filter { it.isNotEmpty() }
        val common = base.zip(target).takeWhile { (left, right) -> left == right }.size
        return (List(base.size - common) { ".." } + target.drop(common)).joinToString("/")
    }

    private fun concatenate(base: String, path: String): String = when {
        base.isEmpty() -> path
        path.isEmpty() -> base
        else -> "$base/$path"
    }

    private fun normalize(path: String, keepTrailingSlash: Boolean = false): String {
        val absolute = isAbsolute(path)
        val segments = mutableListOf<String>()
        for (segment in path.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> when {
                    segments.isNotEmpty() && segments.last() != ".." -> segments.removeAt(segments.lastIndex)
                    !absolute -> segments.add(segment)
                    else -> Unit
                }
                else -> segments.add(segment)
            }
        }
        val normalized = ((if (absolute) "/" else "") + segments.joinToString("/")).ifEmpty { "." }
        return if (keepTrailingSlash && path.endsWith('/') && !normalized.endsWith('/')) "$normalized/" else normalized
    }
}
