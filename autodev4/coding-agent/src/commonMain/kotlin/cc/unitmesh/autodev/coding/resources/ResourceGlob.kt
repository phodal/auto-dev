package cc.unitmesh.autodev.coding.resources

internal fun resourcePosix(path: String, separator: String): String =
    if (separator == "/") path else path.replace(separator, "/")

internal fun slashPath(path: String): String = path.replace('\\', '/')

internal fun stripDotPrefix(path: String): String =
    if (path.startsWith("./") || path.startsWith(".\\")) path.substring(2) else path

internal fun overridePattern(value: String): Boolean =
    value.startsWith("!") || value.startsWith("+") || value.startsWith("-")

internal fun globPattern(value: String): Boolean = '*' in value || '?' in value

// Slash-separated package globs: * and ? stay in one segment, ** may cross directories.
internal fun globMatch(value: String, pattern: String): Boolean {
    val source = StringBuilder("^")
    var index = 0
    while (index < pattern.length) {
        val char = pattern[index]
        when {
            char == '*' && index + 1 < pattern.length && pattern[index + 1] == '*' -> {
                source.append(".*")
                index += 2
                if (index < pattern.length && pattern[index] == '/') index += 1
            }
            char == '*' -> {
                source.append("[^/]*")
                index += 1
            }
            char == '?' -> {
                source.append("[^/]")
                index += 1
            }
            char == '.' || char == '(' || char == ')' || char == '+' || char == '|' ||
                char == '^' || char == '$' || char == '@' || char == '%' || char == '{' ||
                char == '}' || char == '[' || char == ']' || char == '\\' -> {
                source.append('\\').append(char)
                index += 1
            }
            else -> {
                source.append(char)
                index += 1
            }
        }
    }
    source.append('$')
    return Regex(source.toString()).matches(value)
}

internal fun globCollectMatch(relative: String, pattern: String): Boolean {
    if (relative.split('/').any { it != ".." && it.startsWith(".") }) return false
    val normalized = slashPath(stripDotPrefix(pattern))
    return globMatch(relative, normalized) || globMatch("$relative/", normalized) ||
        globMatch(relative, normalized.trimEnd('/'))
}

internal data class ResourceMatchPath(
    val relative: String,
    val name: String,
    val full: String,
    val parentRelative: String? = null,
    val parentName: String? = null,
    val parentFull: String? = null,
) {
    val skill: Boolean get() = name == "SKILL.md"
}

internal fun matchesAnyPattern(
    path: ResourceMatchPath,
    patterns: List<String>,
    separator: String = "/",
): Boolean = patterns.any { pattern ->
    val normalized = resourcePosix(pattern, separator)
    globMatch(path.relative, normalized) || globMatch(path.name, normalized) || globMatch(path.full, normalized) ||
        (path.skill && (
            globMatch(path.parentRelative ?: "", normalized) ||
                globMatch(path.parentName ?: "", normalized) ||
                globMatch(path.parentFull ?: "", normalized)
            ))
}

internal fun matchesExactPattern(
    path: ResourceMatchPath,
    patterns: List<String>,
    separator: String = "/",
): Boolean {
    if (patterns.isEmpty()) return false
    return patterns.any { pattern ->
        val normalized = resourcePosix(stripDotPrefix(pattern), separator)
        normalized == path.relative || normalized == path.full ||
            (path.skill && (normalized == path.parentRelative || normalized == path.parentFull))
    }
}

internal fun applyPatterns(
    allPaths: List<String>,
    patterns: List<String>,
    separator: String,
    matchPath: (String) -> ResourceMatchPath,
): Set<String> {
    val includes = mutableListOf<String>()
    val excludes = mutableListOf<String>()
    val forceIncludes = mutableListOf<String>()
    val forceExcludes = mutableListOf<String>()
    for (pattern in patterns) {
        when {
            pattern.startsWith("+") -> forceIncludes.add(pattern.substring(1))
            pattern.startsWith("-") -> forceExcludes.add(pattern.substring(1))
            pattern.startsWith("!") -> excludes.add(pattern.substring(1))
            else -> includes.add(pattern)
        }
    }
    var result = if (includes.isEmpty()) allPaths.toMutableList()
    else allPaths.filter { matchesAnyPattern(matchPath(it), includes, separator) }.toMutableList()
    if (excludes.isNotEmpty()) {
        result = result.filter { !matchesAnyPattern(matchPath(it), excludes, separator) }.toMutableList()
    }
    for (file in allPaths) {
        if (file !in result && matchesExactPattern(matchPath(file), forceIncludes, separator)) result.add(file)
    }
    if (forceExcludes.isNotEmpty()) {
        result = result.filter { !matchesExactPattern(matchPath(it), forceExcludes, separator) }.toMutableList()
    }
    return result.toSet()
}

internal fun enabledByOverrides(
    path: ResourceMatchPath,
    patterns: List<String>,
    separator: String = "/",
): Boolean {
    val overrides = patterns.filter(::overridePattern)
    val excludes = overrides.filter { it.startsWith("!") }.map { it.substring(1) }
    val forceIncludes = overrides.filter { it.startsWith("+") }.map { it.substring(1) }
    val forceExcludes = overrides.filter { it.startsWith("-") }.map { it.substring(1) }
    var enabled = true
    if (excludes.isNotEmpty() && matchesAnyPattern(path, excludes, separator)) enabled = false
    if (forceIncludes.isNotEmpty() && matchesExactPattern(path, forceIncludes, separator)) enabled = true
    if (forceExcludes.isNotEmpty() && matchesExactPattern(path, forceExcludes, separator)) enabled = false
    return enabled
}

internal fun autoloadState(
    path: ResourceMatchPath,
    patterns: List<String>,
    separator: String = "/",
): Boolean? {
    var state: Boolean? = null
    for (pattern in patterns.filter(::overridePattern)) {
        val target = pattern.substring(1)
        val exact = pattern.startsWith("+") || pattern.startsWith("-")
        val matched = if (exact) matchesExactPattern(path, listOf(target), separator)
        else matchesAnyPattern(path, listOf(target), separator)
        if (matched) state = !pattern.startsWith("-") && !pattern.startsWith("!")
    }
    return state
}

internal fun autoloadMap(
    files: List<String>,
    patterns: List<String>,
    separator: String,
    matchPath: (String) -> ResourceMatchPath,
): Map<String, Boolean> {
    val result = linkedMapOf<String, Boolean>()
    for (pattern in patterns) {
        val target = if (overridePattern(pattern)) pattern.substring(1) else pattern
        val enabled = !pattern.startsWith("-") && !pattern.startsWith("!")
        val exact = pattern.startsWith("+") || pattern.startsWith("-")
        for (file in files) {
            val path = matchPath(file)
            val matched = if (exact) matchesExactPattern(path, listOf(target), separator)
            else matchesAnyPattern(path, listOf(target), separator)
            if (matched) result[file] = enabled
        }
    }
    return result
}
