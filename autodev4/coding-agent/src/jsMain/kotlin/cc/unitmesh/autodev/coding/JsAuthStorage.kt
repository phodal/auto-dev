@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.startPromise
import kotlin.js.Promise
import kotlin.js.json

// Shared read state is isolated per host ConfigValues instance so one host cannot
// observe another host's cached credentials through a matching authPath.
private val authReadStatesByHost: dynamic = js("new WeakMap()")

private fun authSignal(options: dynamic): dynamic =
    if (credMissing(options)) undefined else options.signal

private fun authAbort(options: dynamic) {
    credAbort(authSignal(options))
}

private fun emptyAuthData(): dynamic = js("Object").create(null)

private fun stripAuthBom(text: String): String =
    if (text.isNotEmpty() && text[0] == '\uFEFF') text.substring(1) else text

private class AuthFormatFailure : IllegalArgumentException("Credential storage must contain a JSON object")

private fun parseStorageData(content: dynamic): dynamic {
    if (credMissing(content) || content == "") return emptyAuthData()
    val text = content as? String ?: js("String")(content) as String
    val parsed = try {
        js("JSON").parse(stripAuthBom(text))
    } catch (_: dynamic) {
        throw AuthFormatFailure()
    }
    if (parsed == null || jsTypeOf(parsed) != "object" || js("Array").isArray(parsed) == true) throw AuthFormatFailure()
    return js("Object").assign(emptyAuthData(), parsed)
}

private fun authNextText(outcome: dynamic): String? {
    if (credMissing(outcome)) return null
    val next = outcome.next
    if (credMissing(next)) return null
    return next as? String ?: js("String")(next) as String
}

private fun sharedAuthReadState(host: JsConfigValues, authPath: String): AuthFileReadState {
    var byPath = authReadStatesByHost.get(host)
    if (credMissing(byPath)) {
        byPath = js("new Map()")
        authReadStatesByHost.set(host, byPath)
    }
    var state = byPath.get(authPath)
    if (credMissing(state)) {
        state = AuthFileReadState()
        byPath.set(authPath, state)
    }
    return state.unsafeCast<AuthFileReadState>()
}

private suspend fun raceAuthAbort(operation: Promise<dynamic>, signal: dynamic): dynamic {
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

private class AuthFileReload(
    val controller: dynamic,
    val promise: Promise<dynamic>,
) {
    var readers: Int = 0
}

private class AuthFileReadState {
    var data: dynamic = emptyAuthData()
    var revision: String? = null
    var reload: AuthFileReload? = null
}

/**
 * In-memory AuthStorageBackend. withLock / withLockAsync match Pi:
 * fn(currentText|undefined) returns { result, next? }.
 */
@JsExport
class JsMemoryAuthBackend(initial: String? = null) {
    private var value: String? = initial
    private var asyncChain: Promise<dynamic> = Promise.resolve<dynamic>(undefined)

    fun withLock(fn: dynamic): dynamic {
        val outcome = fn(value ?: undefined)
        val next = authNextText(outcome)
        if (next != null) value = next
        return outcome.result
    }

    fun withLockAsync(fn: dynamic, options: dynamic = undefined): Promise<dynamic> {
        val previous = asyncChain
        val signal = authSignal(options)
        val operation = startPromise {
            credAwait(previous.catch { undefined })
            credAbort(signal)
            val outcome = credAwait(fn(value ?: undefined))
            credAbort(signal)
            val next = authNextText(outcome)
            if (next != null) value = next
            outcome.result
        }
        asyncChain = operation.catch { undefined }
        return startPromise { raceAuthAbort(operation, signal) }
    }
}

/**
 * Credential store over an injected AuthStorageBackend.
 * authPath only coalesces concurrent reads for the same host and path.
 * This class never opens files or reads process environment.
 */
@JsExport
class JsAuthStorage(
    private val storage: dynamic,
    private val configValues: JsConfigValues = JsConfigValues(),
    private val authPath: String? = null,
) {
    private val sharedPath: String? = authPath?.takeIf { it.isNotEmpty() }
    private val file = storage as? JsFileAuthBackend
    private val readState: AuthFileReadState =
        if (sharedPath != null) sharedAuthReadState(configValues, sharedPath) else AuthFileReadState()

    init {
        require(credPresent(storage) && jsTypeOf(storage.withLock) == "function") {
            "Auth storage backend must provide withLock"
        }
        require(jsTypeOf(storage.withLockAsync) == "function") {
            "Auth storage backend must provide withLockAsync"
        }
        if (!isCurrent()) reload()
    }

    private fun isCurrent(): Boolean = readState.revision?.let { file?.revision() == it } == true

    fun reload() {
        var content: dynamic = undefined
        try {
            val reader: (dynamic) -> dynamic = { current ->
                content = current
                json("result" to undefined)
            }
            storage.withLock(reader)
            updateReadState(parseStorageData(content), file?.readRevision)
        } catch (changed: AuthPathChanged) {
            throw changed
        } catch (_: Throwable) {
        } catch (_: dynamic) {
        }
    }

    fun read(provider: String, options: dynamic = undefined): Promise<dynamic> = startPromise {
        // Resolve the suspend call before performing dynamic property access on JS.
        val current = readLatestData(options)
        val credential = current[provider]
        authAbort(options)
        resolveCredential(credential)
    }

    fun list(options: dynamic = undefined): Promise<dynamic> = startPromise {
        val data = readLatestData(options)
        authAbort(options)
        val listed = mutableListOf<dynamic>()
        val entries: Array<dynamic> = js("Object").entries(data)
        for (pair in entries) {
            listed.add(json("providerId" to pair[0], "type" to pair[1].type))
        }
        listed.toTypedArray()
    }

    fun modify(provider: String, fn: dynamic, options: dynamic = undefined): Promise<dynamic> = startPromise {
        var latestData = readState.data
        var written: dynamic = undefined
        val updater: (dynamic) -> Promise<dynamic> = { content ->
            startPromise {
                val currentData = parseStorageData(content)
                val current = currentData[provider]
                val next = credAwait(fn(if (credMissing(current)) undefined else current))
                if (credMissing(next)) {
                    latestData = currentData
                    json("result" to (if (credMissing(current)) undefined else current))
                } else {
                    val merged: dynamic = js("Object").assign(emptyAuthData(), currentData)
                    merged[provider] = next
                    latestData = merged
                    written = next
                    json("result" to next, "next" to js("JSON").stringify(merged, null, 2))
                }
            }
        }
        val result = credAwait(storage.withLockAsync(updater, options))
        updateReadState(latestData)
        if (written?.type == "api_key") {
            val key = written.key
            if (key is String && key != "") configValues.clearConfigValueCacheEntry(key)
        }
        result
    }

    fun delete(provider: String, options: dynamic = undefined): Promise<dynamic> = startPromise {
        var latestData = readState.data
        val updater: (dynamic) -> Promise<dynamic> = { content ->
            startPromise {
                val currentData = parseStorageData(content)
                js("delete currentData[provider]")
                latestData = currentData
                json("result" to undefined, "next" to js("JSON").stringify(currentData, null, 2))
            }
        }
        credAwait(storage.withLockAsync(updater, options))
        updateReadState(latestData)
        undefined
    }

    private fun updateReadState(data: dynamic, revision: String? = null) {
        readState.data = data
        readState.revision = revision
    }

    private fun resolveCredential(credential: dynamic): dynamic {
        if (credMissing(credential)) return undefined
        if (credential.type != "api_key") return credential
        val key = credential.key
        if (credMissing(key) || key !is String) return credential
        val resolved = configValues.resolveConfigValue(key, credential.env)
        val copy = credCopy(credential)
        copy.key = resolved
        return copy
    }

    private suspend fun reloadFromStorageAsync(options: dynamic): dynamic {
        val reader: (dynamic) -> Promise<dynamic> = { content ->
            startPromise {
                val currentData = parseStorageData(content)
                updateReadState(currentData, file?.readRevision)
                json("result" to currentData)
            }
        }
        return credAwait(storage.withLockAsync(reader, options))
    }

    private suspend fun readLatestData(options: dynamic): dynamic {
        authAbort(options)
        val signal = authSignal(options)
        if (sharedPath == null) {
            return try {
                reloadFromStorageAsync(options)
            } catch (error: Throwable) {
                if (credPresent(signal) || (file != null && error !is AuthFormatFailure)) throw error
                readState.data
            } catch (error: dynamic) {
                if (credPresent(signal) || file != null) credThrow(error)
                readState.data
            }
        }
        if (isCurrent()) return readState.data
        if (readState.reload == null) {
            val controller: dynamic = js("new AbortController()")
            val reload = AuthFileReload(
                controller,
                startPromise { reloadFromStorageAsync(json("signal" to controller.signal)) },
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
            return raceAuthAbort(reload.promise, signal)
        } catch (error: Throwable) {
            if (credPresent(signal) || (file != null && error !is AuthFormatFailure)) throw error
            return readState.data
        } catch (error: dynamic) {
            if (credPresent(signal) || file != null) credThrow(error)
            return readState.data
        } finally {
            reload.readers--
            if (reload.readers == 0 && readState.reload === reload) {
                readState.reload = null
                reload.controller.abort()
            }
        }
    }
}
