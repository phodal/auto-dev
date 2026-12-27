package cc.unitmesh.autodev.coding.settings

import kotlinx.serialization.json.*

enum class SettingsScope { GLOBAL, PROJECT }

interface SettingsStorage {
    fun path(scope: SettingsScope): String? = null

    /** Invoke transform once under an exclusive transaction. Null leaves storage untouched. */
    fun withLock(scope: SettingsScope, transform: (String?) -> String?)

    fun read(scope: SettingsScope): String? {
        var result: String? = null
        withLock(scope) { result = it; null }
        return result
    }
}

/** In-memory backend for use from a single owner thread. */
class InMemorySettingsStorage : SettingsStorage {
    private val contents = mutableMapOf<SettingsScope, String>()

    override fun withLock(scope: SettingsScope, transform: (String?) -> String?) {
        transform(contents[scope])?.let { contents[scope] = it }
    }
}

data class SettingsError(val scope: SettingsScope, val path: String?, val error: Exception)
data class SettingsDiagnostic(val type: String, val message: String)

fun collectSettingsDiagnostics(manager: SettingsManager): List<SettingsDiagnostic> =
    manager.drainErrors().map {
        val location = it.path?.let { path -> "settings file $path" } ?: "${it.scope.name.lowercase()} settings"
        SettingsDiagnostic("warning", "Invalid $location: ${it.error.message}")
    }

fun deduplicateDiagnostics(diagnostics: List<SettingsDiagnostic>): List<SettingsDiagnostic> = diagnostics.distinct()

/** A single-owner snapshot. Independent managers coordinate writes through their storage backend. */
class SettingsManager(
    private val storage: SettingsStorage = InMemorySettingsStorage(),
    projectTrusted: Boolean = false,
) {
    private val scopes = mutableMapOf<SettingsScope, JsonObject>()
    private val errors = mutableListOf<SettingsError>()
    private var overridden: JsonObject? = null
    var projectTrusted: Boolean = projectTrusted
        private set

    init {
        reload()
    }

    fun getGlobalSettings(): JsonObject = parseSettings(get(SettingsScope.GLOBAL).toString())
    fun getProjectSettings(): JsonObject = parseSettings(get(SettingsScope.PROJECT).toString())
    fun getSettings(): JsonObject = effective().copySettings().jsonObject

    internal fun effective(): JsonObject =
        overridden ?: mergeSettings(get(SettingsScope.GLOBAL), get(SettingsScope.PROJECT))

    private fun get(scope: SettingsScope): JsonObject = scopes[scope] ?: emptySettings

    fun applyOverrides(values: JsonObject) {
        overridden = mergeSettings(effective(), values.copySettings().jsonObject)
    }

    fun changeProjectTrust(trusted: Boolean) {
        if (projectTrusted == trusted) return
        projectTrusted = trusted
        overridden = null
        scopes.remove(SettingsScope.PROJECT)
        if (trusted) load(SettingsScope.PROJECT)
    }

    fun reload() {
        overridden = null
        load(SettingsScope.GLOBAL)
        if (projectTrusted) load(SettingsScope.PROJECT)
    }

    private fun load(scope: SettingsScope) {
        try {
            scopes[scope] = decode(storage.read(scope))
        } catch (error: Exception) {
            record(scope, error)
        }
    }

    fun drainErrors(): List<SettingsError> = errors.toList().also { errors.clear() }

    private fun record(scope: SettingsScope, error: Exception) {
        errors.add(SettingsError(scope, storage.path(scope), error))
    }

    /** Apply an edit to the freshest persisted document. Failed writes preserve persisted data. */
    fun update(scope: SettingsScope, edit: (JsonObject) -> JsonObject): Boolean {
        check(scope != SettingsScope.PROJECT || projectTrusted) {
            "Project is not trusted; refusing to write project settings"
        }
        return try {
            var updated = emptySettings
            storage.withLock(scope) { raw ->
                val current = decode(raw)
                updated = parseSettings(edit(current).toString())
                if (updated == current) null else settingsJson.encodeToString(JsonObject.serializer(), updated)
            }
            scopes[scope] = updated
            overridden = null
            true
        } catch (error: Exception) {
            record(scope, error)
            false
        }
    }

    fun set(scope: SettingsScope, path: List<String>, value: JsonElement?): Boolean {
        require(path.isNotEmpty())
        return update(scope) { replaceAt(it, path, 0, value) }
    }

    /** Apply a packages edit to the freshest locked document, not a stale snapshot. */
    fun editPackages(scope: SettingsScope, edit: (JsonArray) -> JsonArray): Boolean =
        update(scope) { current ->
            val packages = current["packages"] as? JsonArray ?: JsonArray(emptyList())
            val next = edit(packages)
            if (next == packages) current else JsonObject(current + ("packages" to next))
        }

    internal fun latestErrorMessage(): String? = errors.lastOrNull()?.error?.message

    /** Resolve or create an installation ID inside the global storage transaction. */
    fun getOrCreateDeviceId(newId: () -> String): String {
        var id = ""
        check(update(SettingsScope.GLOBAL) { current ->
            id = current["deviceId"].stringValue()?.takeIf { it.isNotEmpty() } ?: newId()
            JsonObject(current + ("deviceId" to JsonPrimitive(id)))
        }) { "Unable to persist device ID" }
        return id
    }
}

// Keep runtime numbers intact until validation, without sharing caller-owned containers.
private fun JsonElement.copySettings(): JsonElement = when (this) {
    is JsonPrimitive -> this
    is JsonObject -> JsonObject(mapValues { it.value.copySettings() })
    is JsonArray -> JsonArray(map { it.copySettings() })
}

private fun replaceAt(document: JsonObject, path: List<String>, index: Int, value: JsonElement?): JsonObject {
    val key = path[index]
    if (index == path.lastIndex) {
        return JsonObject(if (value == null) document - key else document + (key to value))
    }
    val child = replaceAt(document[key] as? JsonObject ?: emptySettings, path, index + 1, value)
    return JsonObject(document + (key to child))
}

private val settingsJson = Json { prettyPrint = true }
internal val emptySettings = JsonObject(emptyMap())
internal fun parseSettings(raw: String): JsonObject =
    Json.parseToJsonElement(raw.removePrefix("\uFEFF")) as? JsonObject
        ?: error("Expected a JSON object")

internal fun JsonElement?.stringValue(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun decode(raw: String?): JsonObject {
    if (raw.isNullOrEmpty()) return emptySettings
    val values = parseSettings(raw).toMutableMap()
    if ("steeringMode" !in values) values.remove("queueMode")?.let { values["steeringMode"] = it }
    if ("transport" !in values) values["websockets"].booleanValue()?.let {
        values.remove("websockets")
        values["transport"] = JsonPrimitive(if (it) "websocket" else "sse")
    }
    values.remove("showCacheMissNotices").booleanValue()?.let { shown ->
        val notices = settingsDefaults["notices"] as JsonObject
        values["notices"] = JsonObject(notices.mapValues { JsonPrimitive(shown) } +
            (values["notices"] as? JsonObject ?: emptySettings))
    }
    (values["skills"] as? JsonObject)?.let { skills ->
        skills["enableSkillCommands"]?.let { if ("enableSkillCommands" !in values) values["enableSkillCommands"] = it }
        values.remove("skills")
        (skills["customDirectories"] as? JsonArray)?.takeIf { it.isNotEmpty() }?.let { values["skills"] = it }
    }
    (values["retry"] as? JsonObject)?.let { retry ->
        val provider = retry["provider"] as? JsonObject ?: emptySettings
        val delay = retry["maxDelayMs"]
        val migrated = if (delay.numberValue() != null && provider["maxRetryDelayMs"].let { it == null || it == JsonNull }) {
            retry + ("provider" to JsonObject(provider + ("maxRetryDelayMs" to checkNotNull(delay))))
        } else retry
        values["retry"] = JsonObject(migrated - "maxDelayMs")
    }
    return JsonObject(values)
}

internal fun JsonElement?.booleanValue(): Boolean? =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

internal fun JsonElement?.numberValue(): Double? =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it.isFinite() }

private fun mergeObjects(base: JsonObject, overlay: JsonObject): JsonObject {
    val result = base.toMutableMap()
    for ((key, value) in overlay) {
        val previous = result[key]
        result[key] = if (previous is JsonObject && value is JsonObject) mergeObjects(previous, value) else value
    }
    return JsonObject(result)
}

private fun mergeSettings(base: JsonObject, overlay: JsonObject): JsonObject {
    val merged = mergeObjects(base, overlay)
    val inherited = base["defaultTools"] as? JsonArray
    val tools = overlay["defaultTools"] as? JsonArray
    return if (inherited != null && tools != null && tools.isNotEmpty() &&
        tools.all { isToolModifier(it.stringValue()) }
    ) JsonObject(merged + ("defaultTools" to JsonArray(inherited + tools))) else merged
}
