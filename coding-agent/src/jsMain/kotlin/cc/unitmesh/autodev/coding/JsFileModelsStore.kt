@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.startPromise
import kotlin.js.Promise
import kotlin.js.json

// Shared read state is isolated per host identity so one host cannot observe
// another host's cached catalogs through a matching modelsPath.
private val modelsReadStatesByHost: dynamic = js("new WeakMap()")

private class ModelsFileReload(
    val controller: dynamic,
    val promise: Promise<dynamic>,
) {
    var readers: Int = 0
}

private class ModelsFileReadState {
    var data: dynamic = js("({})")
    var revision: String? = null
    var reload: ModelsFileReload? = null
}

private fun modelsSignal(options: dynamic): dynamic =
    if (credMissing(options)) undefined else options.signal

private fun modelsAbort(options: dynamic) {
    credAbort(modelsSignal(options))
}

private fun stripModelsBom(text: String): String =
    if (text.isNotEmpty() && text[0] == '\uFEFF') text.substring(1) else text

private fun parseModels(content: dynamic): dynamic {
    val data = js("Object").create(null)
    if (credMissing(content) || content == "") return data
    val parsed = js("JSON").parse(stripModelsBom(content as String))
    require(parsed != null && jsTypeOf(parsed) == "object" && js("Array").isArray(parsed) != true) {
        "Model storage must contain a JSON object"
    }
    return js("Object").assign(data, parsed)
}

private fun sharedModelsReadState(host: dynamic, modelsPath: String, injected: dynamic): ModelsFileReadState {
    var bucket = modelsReadStatesByHost.get(host)
    if (credMissing(bucket)) {
        bucket = js("({ files: new Map(), backends: new WeakMap() })")
        modelsReadStatesByHost.set(host, bucket)
    }
    // A path key has meaning only within the storage backend that supplied it.
    var byPath = bucket.files
    if (credPresent(injected)) {
        byPath = bucket.backends.get(injected)
        if (credMissing(byPath)) {
            byPath = js("new Map()")
            bucket.backends.set(injected, byPath)
        }
    }
    var state = byPath.get(modelsPath)
    if (credMissing(state)) {
        state = ModelsFileReadState()
        byPath.set(modelsPath, state)
    }
    return state.unsafeCast<ModelsFileReadState>()
}

private suspend fun raceModelsAbort(operation: Promise<dynamic>, signal: dynamic): dynamic {
    if (credMissing(signal)) return credAwait(operation)
    if (signal.aborted == true) {
        operation.catch { undefined }
        credThrow(credAbortReason(signal))
    }
    val raced: Promise<dynamic> = Promise { resolveGate, rejectGate ->
        var settled = false
        val finish: (dynamic) -> Unit = { value ->
            if (!settled) {
                settled = true
                resolveGate(value)
            }
        }
        val fail: (dynamic) -> Unit = { error ->
            if (!settled) {
                settled = true
                rejectGate(error)
            }
        }
        val onAbort: () -> Unit = {
            operation.catch { undefined }
            fail(credAbortReason(signal))
        }
        signal.addEventListener("abort", onAbort, json("once" to true))
        operation.then<dynamic>({ value ->
            signal.removeEventListener("abort", onAbort)
            finish(value)
            null
        }, { error ->
            signal.removeEventListener("abort", onAbort)
            fail(error)
            null
        })
        if (signal.aborted == true) onAbort()
    }
    return credAwait(raced)
}

private fun checkedModelsPath(value: String, host: dynamic): String {
    require(value.isNotEmpty()) { "modelsPath must be an absolute JSON file" }
    require('\u0000' !in value) { "modelsPath must be an absolute JSON file" }
    val parts = value.split('/', '\\')
    require(".." !in parts) { "modelsPath must not contain path traversal" }
    val absolute = if (credPresent(host) && jsTypeOf(host.path?.isAbsolute) == "function") {
        host.path.isAbsolute(value) == true
    } else {
        value.startsWith("/") ||
            (value.length >= 3 && value[1] == ':' && (value[2] == '/' || value[2] == '\\'))
    }
    require(absolute) { "modelsPath must be an absolute JSON file" }
    val name = parts.last()
    val windows = credPresent(host) && jsTypeOf(host.platform) == "function" && host.platform() == "win32"
    require(name.length > 5 && name.endsWith(".json", ignoreCase = windows)) {
        "modelsPath must be an absolute JSON file"
    }
    return value
}

/**
 * Locked JSON models store matching Pi FileModelsStore.
 * The caller supplies an explicit absolute JSON path and either an injected
 * AuthStorageBackend or a host that can open JsFileAuthBackend.
 * This class never reads a default agent directory or process environment.
 */
@JsExport
class JsFileModelsStore(
    modelsPath: String,
    options: dynamic,
) {
    private val storage: dynamic
    private val file: JsFileAuthBackend?
    private val readState: ModelsFileReadState

    init {
        require(credPresent(options) && jsTypeOf(options) == "object") {
            "Models store options are required"
        }
        val injected = options.storage
        val host = options.host
        storage = if (credPresent(injected)) {
            injected
        } else {
            require(credPresent(host)) { "Models store host is required" }
            JsFileAuthBackend(checkedModelsPath(modelsPath, host), host)
        }
        require(jsTypeOf(storage.withLockAsync) == "function") {
            "Models store backend must provide withLockAsync"
        }
        file = storage as? JsFileAuthBackend
        val owner = if (credPresent(host)) host else storage
        require(jsTypeOf(owner) == "object") { "Models store host is required" }
        val path = checkedModelsPath(modelsPath, host)
        readState = sharedModelsReadState(owner, path, injected)
    }

    fun read(providerId: String, options: dynamic = undefined): Promise<dynamic> = startPromise {
        val catalog = readLatest(options)
        val entry = catalog[providerId]
        modelsAbort(options)
        if (credMissing(entry)) undefined else cloneEntry(entry)
    }

    fun write(providerId: String, entry: dynamic, options: dynamic = undefined): Promise<dynamic> = startPromise {
        var latest: dynamic = undefined
        val updater: (dynamic) -> Promise<dynamic> = { content ->
            startPromise {
                val current = parseModels(content)
                current[providerId] = cloneEntry(entry)
                latest = current
                json("result" to undefined, "next" to js("JSON").stringify(current, null, 2))
            }
        }
        credAwait(storage.withLockAsync(updater, options))
        if (credPresent(latest)) updateReadState(latest)
        undefined
    }

    fun delete(providerId: String, options: dynamic = undefined): Promise<dynamic> = startPromise {
        var latest: dynamic = undefined
        val updater: (dynamic) -> Promise<dynamic> = { content ->
            startPromise {
                val current = parseModels(content)
                js("delete current[providerId]")
                latest = current
                json("result" to undefined, "next" to js("JSON").stringify(current, null, 2))
            }
        }
        credAwait(storage.withLockAsync(updater, options))
        if (credPresent(latest)) updateReadState(latest)
        undefined
    }

    private fun currentRevision(): String? = file?.revision()

    private fun updateReadState(data: dynamic, revision: String? = null) {
        readState.data = data
        readState.revision = revision
    }

    private suspend fun reloadFromStorage(options: dynamic): dynamic {
        val reader: (dynamic) -> Promise<dynamic> = { content ->
            startPromise {
                val data = parseModels(content)
                updateReadState(data, file?.readRevision)
                json("result" to data)
            }
        }
        return credAwait(storage.withLockAsync(reader, options))
    }

    private suspend fun readLatest(options: dynamic): dynamic {
        modelsAbort(options)
        val signal = modelsSignal(options)
        val revision = currentRevision()
        if (revision != null && revision == readState.revision) return readState.data
        if (readState.reload == null) {
            val controller: dynamic = js("new AbortController()")
            val reload = ModelsFileReload(
                controller,
                startPromise { reloadFromStorage(json("signal" to controller.signal)) },
            )
            readState.reload = reload
            reload.promise.then<dynamic>({
                if (readState.reload === reload) readState.reload = null
                undefined
            }, {
                if (readState.reload === reload) readState.reload = null
                undefined
            })
        }
        val reload = readState.reload!!
        reload.readers++
        try {
            return raceModelsAbort(reload.promise, signal)
        } finally {
            reload.readers--
            if (reload.readers == 0 && readState.reload === reload) {
                readState.reload = null
                reload.controller.abort()
            }
        }
    }
}
