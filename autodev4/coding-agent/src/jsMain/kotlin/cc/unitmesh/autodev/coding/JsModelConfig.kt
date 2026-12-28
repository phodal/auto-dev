@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import kotlin.js.json

/** Validate both SDK and service catalog locations before a host opens the path. */
@JsExport
fun jsCatalogPath(value: dynamic): String? {
    if (value == null) return null
    val path = value as? String
    require(!path.isNullOrEmpty()) { "modelsPath must be an absolute JSON file path" }
    val windows = js("typeof process !== 'undefined' && process.platform === 'win32'") as Boolean
    val absolute = path.startsWith('/') || windows && (path.startsWith('\\') ||
        path.length >= 3 && path[0].isLetter() && path[1] == ':' && path[2] in "/\\")
    require(absolute) { "modelsPath must be an absolute path" }
    val parts = path.split('/', '\\')
    require('\u0000' !in path && ".." !in parts) { "modelsPath must not contain path traversal" }
    val name = parts.last().lowercase()
    require(name != "auth.json" && !name.startsWith(".env")) { "modelsPath must not point to credential files" }
    return path
}

/** Regular files and missing catalog paths must still be JSON files. Directories are classified later. */
@JsExport
fun jsCatalogFilePath(value: dynamic): String? {
    val path = jsCatalogPath(value) ?: return null
    val name = path.split('/', '\\').last().lowercase()
    require(name.endsWith(".json")) { "modelsPath must be a JSON file" }
    return path
}

/** Parsed provider settings. Commands are rejected and no environment is read. */
@JsExport
class JsModelConfig private constructor(
    private val providers: Map<String, dynamic>,
    private val error: String?,
) {
    fun getProvider(providerId: String): dynamic = providers[providerId] ?: undefined

    fun getProviderIds(): Array<String> = providers.keys.toTypedArray()

    fun getError(): dynamic = error ?: undefined

    companion object {
        fun empty(): JsModelConfig = JsModelConfig(emptyMap(), null)

        fun failed(message: String): JsModelConfig = JsModelConfig(emptyMap(), message)

        fun parse(text: String, path: String?, allowCommands: Boolean = false): JsModelConfig {
            val file = path ?: "models.json"
            val parsed: dynamic = try {
                js("JSON").parse(stripCatalogText(text))
            } catch (error: Throwable) {
                return failed("Failed to parse models.json: ${error.message ?: error}\n\nFile: $file")
            } catch (error: dynamic) {
                return failed("Failed to parse models.json: ${js("String")(error)}\n\nFile: $file")
            }
            val problem = validateCatalog(parsed, allowCommands)
            if (problem != null) return failed("Invalid models.json schema:\n$problem\n\nFile: $file")
            val next = linkedMapOf<String, dynamic>()
            val table = parsed.providers
            val ids: Array<String> = js("Object").keys(table)
            for (id in ids) next[id] = isolateCatalogProvider(table[id])
            return JsModelConfig(next, null)
        }

        fun fromDynamic(value: dynamic): JsModelConfig {
            if (value == null || jsTypeOf(value) == "undefined") return empty()
            if (value is JsModelConfig) return value
            if (jsTypeOf(value.getProvider) == "function" && jsTypeOf(value.getProviderIds) == "function") {
                val next = linkedMapOf<String, dynamic>()
                val ids: Array<String> = value.getProviderIds()
                for (id in ids) {
                    val provider = value.getProvider(id)
                    if (provider != null && jsTypeOf(provider) != "undefined") next[id] = isolateCatalogProvider(provider)
                }
                val raw = value.getError?.call(value)
                val error = if (raw == null || jsTypeOf(raw) == "undefined") null else raw as? String
                return JsModelConfig(next, error)
            }
            if (value.providers != null) return parse(js("JSON").stringify(value) as String, null)
            return failed("Invalid models.json schema:\n  - providers: expected an object")
        }
    }
}

@JsExport
fun jsParseModelConfig(text: String, path: String?, configValues: JsConfigValues? = null): JsModelConfig =
    JsModelConfig.parse(text, path, configValues?.allowsCommands == true)

@JsExport
fun jsEmptyModelConfig(): JsModelConfig = JsModelConfig.empty()

@JsExport
fun jsFailedModelConfig(message: String): JsModelConfig = JsModelConfig.failed(message)

private fun stripCatalogText(text: String): String {
    val withoutBom = if (text.isNotEmpty() && text[0].code == 0xFEFF) text.substring(1) else text
    return stripJsonComments(withoutBom)
}

private fun stripJsonComments(input: String): String {
    val out = StringBuilder(input.length)
    var i = 0
    var inString = false
    var escape = false
    while (i < input.length) {
        val ch = input[i]
        if (inString) {
            out.append(ch)
            if (escape) escape = false
            else if (ch == '\\') escape = true
            else if (ch == '"') inString = false
            i++
            continue
        }
        if (ch == '"') {
            inString = true
            out.append(ch)
            i++
            continue
        }
        if (ch == '/' && i + 1 < input.length && input[i + 1] == '/') {
            i += 2
            while (i < input.length && input[i] != '\n') i++
            continue
        }
        out.append(ch)
        i++
    }
    return out.toString().replace(Regex(",(\\s*[}\\]])"), "$1")
}

private fun validateCatalog(value: dynamic, allowCommands: Boolean): String? {
    if (value == null || jsTypeOf(value) != "object" || js("Array").isArray(value) == true) {
        return "  - root: must be an object"
    }
    val providers = value.providers
    if (providers == null || jsTypeOf(providers) != "object" || js("Array").isArray(providers) == true) {
        return "  - providers: expected an object"
    }
    val lines = mutableListOf<String>()
    val ids: Array<String> = js("Object").keys(providers)
    for (id in ids) {
        val provider = providers[id]
        if (provider == null || jsTypeOf(provider) != "object" || js("Array").isArray(provider) == true) {
            lines.add("  - providers.$id: expected an object")
            continue
        }
        if (!allowCommands) commandProblem(provider.apiKey, "providers.$id.apiKey")?.let(lines::add)
        headerProblems(provider.headers, "providers.$id.headers", lines, allowCommands)
        val models = provider.models
        if (models != null && jsTypeOf(models) != "undefined") {
            if (js("Array").isArray(models) != true) lines.add("  - providers.$id.models: expected an array")
            else {
                val entries = models.unsafeCast<Array<dynamic>>()
                for (index in entries.indices) {
                    val entry = entries[index]
                    val prefix = "providers.$id.models.$index"
                    if (entry == null || jsTypeOf(entry) != "object" || js("Array").isArray(entry) == true) {
                        lines.add("  - $prefix: expected an object")
                        continue
                    }
                    val modelId = entry.id as? String
                    if (modelId.isNullOrBlank()) lines.add("  - $prefix.id: must be a non-empty string")
                    val type = entry.type as? String
                    if (type != null && type != "chat" && type != "image" && type != "classifier") {
                        lines.add("  - $prefix.type: must be \"chat\", \"image\" or \"classifier\"")
                    }
                    headerProblems(entry.headers, "$prefix.headers", lines, allowCommands)
                }
            }
        }
        overrideProblems(provider.modelOverrides, "providers.$id.modelOverrides", lines, allowCommands)
        overrideProblems(provider.imageModelOverrides, "providers.$id.imageModelOverrides", lines, allowCommands)
        overrideProblems(provider.classifierModelOverrides, "providers.$id.classifierModelOverrides", lines, allowCommands)
    }
    return if (lines.isEmpty()) null else lines.joinToString("\n")
}

private fun overrideProblems(table: dynamic, path: String, lines: MutableList<String>, allowCommands: Boolean) {
    if (table == null || jsTypeOf(table) == "undefined") return
    if (jsTypeOf(table) != "object" || js("Array").isArray(table) == true) {
        lines.add("  - $path: expected an object")
        return
    }
    val ids: Array<String> = js("Object").keys(table)
    for (id in ids) headerProblems(table[id]?.headers, "$path.$id.headers", lines, allowCommands)
}

private fun headerProblems(headers: dynamic, path: String, lines: MutableList<String>, allowCommands: Boolean) {
    if (headers == null || jsTypeOf(headers) == "undefined") return
    if (jsTypeOf(headers) != "object" || js("Array").isArray(headers) == true) {
        lines.add("  - $path: expected an object")
        return
    }
    if (allowCommands) return
    val names: Array<String> = js("Object").keys(headers)
    for (name in names) commandProblem(headers[name], "$path.$name")?.let(lines::add)
}

private fun commandProblem(value: dynamic, path: String): String? {
    val text = value as? String ?: return null
    return if (text.startsWith("!")) "  - $path: command values are not supported" else null
}

private fun isolateCatalogProvider(provider: dynamic): dynamic {
    val copy: dynamic = js("Object").assign(json(), provider)
    if (copy.models != null && js("Array").isArray(copy.models) == true) {
        val models: Array<dynamic> = copy.models.unsafeCast<Array<dynamic>>()
        copy.models = models.map { model -> js("Object").assign(json(), model) }.toTypedArray()
    }
    if (copy.headers != null) copy.headers = js("Object").assign(json(), copy.headers)
    for (name in listOf("modelOverrides", "imageModelOverrides", "classifierModelOverrides")) {
        val table = copy[name] ?: continue
        val isolated = json()
        val keys: Array<String> = js("Object").keys(table)
        for (key in keys) isolated[key] = js("Object").assign(json(), table[key])
        copy[name] = isolated
    }
    js("Object").freeze(copy)
    return copy
}
