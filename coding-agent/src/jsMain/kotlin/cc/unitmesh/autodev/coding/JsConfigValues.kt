@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.coding.models.ConfigValueResolver
import kotlin.js.json

@JsExport
class JsConfigValues(private val host: dynamic = undefined) {
    private val resolver = ConfigValueResolver(
        environment = { name -> readEnvironment(name) },
        execute = if (hasExecute()) ({ command -> runExecute(command) }) else null,
    )

    val allowsCommands: Boolean get() = resolver.allowsCommands

    fun getConfigValueEnvVarName(config: String): dynamic =
        resolver.getConfigValueEnvVarName(config) ?: undefined

    fun getConfigValueEnvVarNames(config: String): Array<String> =
        resolver.getConfigValueEnvVarNames(config).toTypedArray()

    fun getMissingConfigValueEnvVarNames(config: String, env: dynamic = undefined): Array<String> =
        resolver.getMissingConfigValueEnvVarNames(config, envMap(env)).toTypedArray()

    fun isCommandConfigValue(config: String): Boolean = resolver.isCommandConfigValue(config)

    fun isConfigValueConfigured(config: String, env: dynamic = undefined): Boolean =
        resolver.isConfigValueConfigured(config, envMap(env))

    fun resolveConfigValue(value: String, env: dynamic = undefined): dynamic =
        resolver.resolveConfigValue(value, envMap(env)) ?: undefined

    fun resolveConfigValueUncached(value: String, env: dynamic = undefined): dynamic =
        resolver.resolveConfigValueUncached(value, envMap(env)) ?: undefined

    fun resolveConfigValueOrThrow(value: String, description: String, env: dynamic = undefined): String =
        resolver.resolveConfigValueOrThrow(value, description, envMap(env))

    fun resolveHeaders(headers: dynamic, env: dynamic = undefined): dynamic =
        exportHeaders(resolver.resolveHeaders(headersMap(headers), envMap(env)))

    fun resolveHeadersOrThrow(headers: dynamic, description: String, env: dynamic = undefined): dynamic =
        exportHeaders(resolver.resolveHeadersOrThrow(headersMap(headers), description, envMap(env)))

    fun clearConfigValueCacheEntry(config: String) {
        resolver.clearConfigValueCacheEntry(config)
    }

    fun clearConfigValueCache() {
        resolver.clearConfigValueCache()
    }

    private fun hasExecute(): Boolean =
        host != null && jsTypeOf(host) != "undefined" && jsTypeOf(host.execute) == "function"

    private fun readEnvironment(name: String): String? {
        if (host == null || jsTypeOf(host) == "undefined" || jsTypeOf(host.environment) != "function") return null
        val value = host.environment(name)
        return if (value == null || jsTypeOf(value) == "undefined") null else value as? String
    }

    private fun runExecute(command: String): String? {
        return try {
            val value = host.execute(command)
            if (value == null || jsTypeOf(value) == "undefined") null else value as? String
        } catch (_: Throwable) {
            null
        } catch (_: dynamic) {
            null
        }
    }
}

private fun envMap(env: dynamic): Map<String, String>? {
    if (env == null || jsTypeOf(env) == "undefined") return null
    val result = linkedMapOf<String, String>()
    val keys: Array<String> = js("Object").keys(env)
    for (key in keys) {
        val value = env[key]
        if (value is String) result[key] = value
    }
    return result
}

private fun headersMap(headers: dynamic): Map<String, String>? {
    if (headers == null || jsTypeOf(headers) == "undefined") return null
    val result = linkedMapOf<String, String>()
    val keys: Array<String> = js("Object").keys(headers)
    for (key in keys) {
        val value = headers[key]
        result[key] = if (value is String) value else js("String")(value) as String
    }
    return result
}

private fun exportHeaders(headers: Map<String, String>?): dynamic {
    if (headers == null) return undefined
    val result = json()
    for ((key, value) in headers) result[key] = value
    return result
}
