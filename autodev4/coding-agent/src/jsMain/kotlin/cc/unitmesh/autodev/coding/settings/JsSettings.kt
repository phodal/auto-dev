@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.settings

import kotlinx.serialization.json.*
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

private fun scope(name: String) = SettingsScope.valueOf(name.uppercase())

// JSON.stringify turns non-finite numbers into null. Only persisted settings use that conversion.
private fun runtimeValue(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is String -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is Array<*> -> JsonArray(value.map { runtimeValue(it) })
    else -> buildJsonObject {
        for (key in js("Object").keys(value).unsafeCast<Array<String>>()) {
            val field = value.asDynamic()[key]
            if (field !== undefined) put(key, runtimeValue(field))
        }
    }
}

private fun JsonElement.toRuntimeValue(): dynamic = when (this) {
    is JsonObject -> js("Object").fromEntries(
        entries.map { arrayOf<Any?>(it.key, it.value.toRuntimeValue()) }.toTypedArray()
    )
    is JsonArray -> Array<Any?>(size) { get(it).toRuntimeValue() }
    is JsonPrimitive -> when {
        this == JsonNull -> null
        isString -> content
        else -> booleanOrNull ?: js("Number")(content)
    }
}

@JsExport
fun jsSettingsDefaults(): String = settingsDefaults.toString()

@JsExport
fun jsDefaultToolNames(): Array<String> = defaultToolNames.toTypedArray()

@JsExport
fun jsCacheWarmingModes(): Array<String> = cacheWarmingModes.toTypedArray()

@JsExport
fun jsApplyToolModifiers(base: Array<String>, entries: Array<String>): Array<String> =
    applyToolModifiers(base.asList(), entries.asList()).toTypedArray()

@JsExport
fun jsGetToolListError(entries: Array<String>): String? = getToolListError(entries.asList())

@JsExport
fun jsIsToolModifier(entry: String?): Boolean = isToolModifier(entry)

@JsExport
class JsSettingsManager(
    readContent: (String) -> Array<String?>,
    transaction: (String, (String?) -> String?) -> String?,
    location: (String) -> String?,
    trusted: Boolean,
) {
    private val manager = SettingsManager(object : SettingsStorage {
        override fun path(scope: SettingsScope): String? = location(scope.name.lowercase())
        override fun read(scope: SettingsScope): String? {
            val (content, failure) = readContent(scope.name.lowercase())
            check(failure == null) { failure.orEmpty() }
            return content
        }
        override fun withLock(scope: SettingsScope, transform: (String?) -> String?) {
            val failure = transaction(scope.name.lowercase(), transform)
            check(failure == null) { failure.orEmpty() }
        }
    }, trusted)

    fun snapshot(layer: String): String = when (layer) {
        "global" -> manager.getGlobalSettings().toString()
        "project" -> manager.getProjectSettings().toString()
        else -> JSON.stringify(runtimeSnapshot())
    }

    fun runtimeSnapshot(): dynamic = manager.effective().toRuntimeValue()
    fun runtimeOverrides(values: dynamic) = manager.applyOverrides(runtimeValue(values).jsonObject)

    fun reload() = manager.reload()
    fun isTrusted(): Boolean = manager.projectTrusted
    fun trust(value: Boolean) = manager.changeProjectTrust(value)
    fun overrides(raw: String) = manager.applyOverrides(parseSettings(raw))
    fun set(layer: String, path: Array<String>, raw: String?) {
        manager.set(scope(layer), path.asList(), raw?.let { Json.parseToJsonElement(it) })
    }

    fun patch(layer: String, raw: String) {
        val fields = parseSettings(raw)
        manager.update(scope(layer)) { JsonObject(it + fields) }
    }

    fun editPackages(layer: String, edit: (dynamic) -> dynamic) {
        val ok = manager.editPackages(scope(layer)) { current ->
            val next = runtimeValue(edit(current.toRuntimeValue()))
            next as? JsonArray ?: error("packages edit must return an array")
        }
        if (!ok) error(manager.latestErrorMessage() ?: "Settings write failed")
    }

    fun errors(): Array<Array<String?>> = manager.drainErrors().map {
        arrayOf(it.scope.name.lowercase(), it.path, it.error.message)
    }.toTypedArray()

    fun compaction(provider: String?, model: String?): String = manager.getCompactionSettings(provider, model).toString()
    fun compactionEnabled(): Boolean = manager.getCompactionEnabled()
    fun compactionToken(key: String, provider: String?, model: String?): Double =
        checkNotNull(manager.getCompactionTokenSetting(key, provider, model).numberValue())

    fun timeout(key: String, fallback: Double?): Double? = manager.getTimeoutMs(key, fallback)
    fun tools(): String? = manager.getDefaultTools()?.let { JsonArray(it.map(::JsonPrimitive)).toString() }
    fun projectTrust(): String = manager.getDefaultProjectTrust()
    fun warming(): String = manager.getCacheWarmingMode()
    fun deviceId(makeId: () -> String): String = manager.getOrCreateDeviceId(makeId)
}
