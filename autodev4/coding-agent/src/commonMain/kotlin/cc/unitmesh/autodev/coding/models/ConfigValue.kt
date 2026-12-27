package cc.unitmesh.autodev.coding.models

private sealed class ConfigValuePart {
    class Literal(val value: String) : ConfigValuePart()
    class Env(val name: String) : ConfigValuePart()
}

private fun isEnvVarName(name: String): Boolean {
    if (name.isEmpty() || !isEnvVarStart(name[0])) return false
    for (index in 1 until name.length) if (!isEnvVarPart(name[index])) return false
    return true
}

private fun isEnvVarStart(ch: Char): Boolean = ch == '_' || ch in 'A'..'Z' || ch in 'a'..'z'

private fun isEnvVarPart(ch: Char): Boolean = isEnvVarStart(ch) || ch in '0'..'9'

private fun envVarPrefixEnd(config: String, start: Int): Int {
    if (start >= config.length || !isEnvVarStart(config[start])) return start
    var index = start + 1
    while (index < config.length && isEnvVarPart(config[index])) index++
    return index
}

private fun parseConfigValueTemplate(config: String): List<ConfigValuePart> {
    val parts = mutableListOf<ConfigValuePart>()
    val literal = StringBuilder()
    var remainderHasClosingBrace = true

    fun flushLiteral() {
        if (literal.isEmpty()) return
        parts.add(ConfigValuePart.Literal(literal.toString()))
        literal.clear()
    }

    fun findClosingBrace(from: Int): Int {
        if (!remainderHasClosingBrace) return -1
        var cursor = from
        while (cursor < config.length) {
            if (config[cursor] == '}') return cursor
            cursor++
        }
        remainderHasClosingBrace = false
        return -1
    }

    var index = 0
    while (index < config.length) {
        if (config[index] != '$') {
            literal.append(config[index])
            index++
            continue
        }
        val nextChar = config.getOrNull(index + 1)
        if (nextChar == '$' || nextChar == '!') {
            literal.append(nextChar)
            index += 2
            continue
        }
        if (nextChar == '{') {
            val endIndex = findClosingBrace(index + 2)
            if (endIndex < 0) {
                literal.append('$')
                index++
                continue
            }
            val name = config.substring(index + 2, endIndex)
            if (isEnvVarName(name)) {
                flushLiteral()
                parts.add(ConfigValuePart.Env(name))
            } else {
                literal.append(config.substring(index, endIndex + 1))
            }
            index = endIndex + 1
            continue
        }
        val prefixEnd = envVarPrefixEnd(config, index + 1)
        if (prefixEnd > index + 1) {
            flushLiteral()
            parts.add(ConfigValuePart.Env(config.substring(index + 1, prefixEnd)))
            index = prefixEnd
            continue
        }
        literal.append('$')
        index++
    }
    flushLiteral()
    return parts
}

private fun templateParts(config: String): List<ConfigValuePart>? =
    if (config.startsWith("!")) null else parseConfigValueTemplate(config)

private fun envVarNames(parts: List<ConfigValuePart>): List<String> {
    val names = LinkedHashSet<String>()
    for (part in parts) {
        if (part is ConfigValuePart.Env) names.add(part.name)
    }
    return names.toList()
}

private fun present(value: String?): String? = value?.takeIf { it.isNotEmpty() }

/**
 * Shared config-value parser and resolver. Hosts supply environment and command execution.
 * This type never reads process environment or starts a command.
 */
class ConfigValueResolver(
    private val environment: (String) -> String? = { null },
    private val execute: ((String) -> String?)? = null,
) {
    private val commandCache = mutableMapOf<String, String?>()

    val allowsCommands: Boolean get() = execute != null

    fun getConfigValueEnvVarName(config: String): String? {
        val parts = templateParts(config) ?: return null
        val only = parts.singleOrNull()
        return (only as? ConfigValuePart.Env)?.name
    }

    fun getConfigValueEnvVarNames(config: String): List<String> =
        templateParts(config)?.let(::envVarNames) ?: emptyList()

    fun getMissingConfigValueEnvVarNames(config: String, env: Map<String, String>? = null): List<String> =
        getConfigValueEnvVarNames(config).filter { lookup(it, env) == null }

    fun isCommandConfigValue(config: String): Boolean = config.startsWith("!")

    fun isConfigValueConfigured(config: String, env: Map<String, String>? = null): Boolean {
        if (isCommandConfigValue(config)) return allowsCommands
        return getMissingConfigValueEnvVarNames(config, env).isEmpty()
    }

    fun resolveConfigValue(config: String, env: Map<String, String>? = null): String? {
        if (isCommandConfigValue(config)) return executeCommand(config, cached = true)
        return resolveTemplate(parseConfigValueTemplate(config), env)
    }

    fun resolveConfigValueUncached(config: String, env: Map<String, String>? = null): String? {
        if (isCommandConfigValue(config)) return executeCommand(config, cached = false)
        return resolveTemplate(parseConfigValueTemplate(config), env)
    }

    fun resolveConfigValueOrThrow(
        config: String,
        description: String,
        env: Map<String, String>? = null,
    ): String {
        val resolved = resolveConfigValueUncached(config, env)
        if (resolved != null) return resolved
        if (isCommandConfigValue(config)) {
            error("Failed to resolve $description from shell command")
        }
        val missing = getMissingConfigValueEnvVarNames(config, env)
        if (missing.size == 1) {
            error("Failed to resolve $description from environment variable: ${missing[0]}")
        }
        if (missing.size > 1) {
            error("Failed to resolve $description from environment variables: ${missing.joinToString(", ")}")
        }
        error("Failed to resolve $description")
    }

    fun resolveHeaders(
        headers: Map<String, String>?,
        env: Map<String, String>? = null,
    ): Map<String, String>? {
        if (headers == null) return null
        val resolved = linkedMapOf<String, String>()
        for ((key, value) in headers) {
            val resolvedValue = resolveConfigValue(value, env)
            if (!resolvedValue.isNullOrEmpty()) resolved[key] = resolvedValue
        }
        return resolved.ifEmpty { null }
    }

    fun resolveHeadersOrThrow(
        headers: Map<String, String>?,
        description: String,
        env: Map<String, String>? = null,
    ): Map<String, String>? {
        if (headers == null) return null
        val resolved = linkedMapOf<String, String>()
        for ((key, value) in headers) {
            resolved[key] = resolveConfigValueOrThrow(value, "$description header \"$key\"", env)
        }
        return resolved.ifEmpty { null }
    }

    fun clearConfigValueCacheEntry(config: String) {
        commandCache.remove(config)
    }

    fun clearConfigValueCache() {
        commandCache.clear()
    }

    private fun lookup(name: String, env: Map<String, String>?): String? =
        present(env?.get(name)) ?: present(environment(name))

    private fun resolveTemplate(parts: List<ConfigValuePart>, env: Map<String, String>?): String? {
        val resolved = StringBuilder()
        for (part in parts) {
            when (part) {
                is ConfigValuePart.Literal -> resolved.append(part.value)
                is ConfigValuePart.Env -> resolved.append(lookup(part.name, env) ?: return null)
            }
        }
        return resolved.toString()
    }

    private fun executeCommand(config: String, cached: Boolean): String? {
        if (cached && commandCache.containsKey(config)) return commandCache[config]
        val result = executeCommandUncached(config)
        if (cached) commandCache[config] = result
        return result
    }

    private fun executeCommandUncached(config: String): String? {
        val runner = execute ?: return null
        val raw = try {
            runner(config.substring(1))
        } catch (_: Throwable) {
            return null
        }
        return present(raw?.trim())
    }
}
