package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.startPromise
import kotlin.js.Date
import kotlin.js.Promise
import kotlin.js.json
import kotlinx.coroutines.await

internal fun credMissing(value: dynamic): Boolean = value == null || jsTypeOf(value) == "undefined"

internal fun credPresent(value: dynamic): Boolean = !credMissing(value)

internal fun credCopy(value: dynamic): dynamic {
    if (credMissing(value)) return undefined
    val copy: dynamic = js("Object").assign(json(), value)
    if (credPresent(copy.env)) copy.env = js("Object").assign(json(), copy.env)
    return copy
}

internal fun credThrow(error: dynamic): Nothing {
    js("throw error")
    throw IllegalStateException("JS throw failed")
}

/** Await a host promise without converting JS Error rejections into IllegalStateException. */
internal suspend fun credAwait(value: dynamic): dynamic {
    if (credMissing(value) || jsTypeOf(value.then) != "function") return value
    return try {
        Promise.resolve<dynamic>(value).await()
    } catch (error: Throwable) {
        throw error
    } catch (error: dynamic) {
        credThrow(error)
    }
}

internal fun credHide(target: dynamic, key: String, value: dynamic) {
    js("Object").defineProperty(
        target,
        key,
        json("value" to value, "enumerable" to false, "configurable" to true),
    )
}

internal fun credAbort(signal: dynamic) {
    if (signal?.aborted == true) signal.throwIfAborted()
}

internal fun credAbortReason(signal: dynamic): dynamic {
    if (credPresent(signal?.reason)) return signal.reason
    val error: dynamic = js("new Error('The operation was aborted')")
    error.name = "AbortError"
    return error
}

internal fun credSyncError(providerId: String, operation: String, credential: dynamic, cause: dynamic): dynamic {
    val error: dynamic = js("new Error()")
    error.name = "CredentialSynchronizationError"
    error.message = "Credential " + operation + " committed for " + providerId + ", but local synchronization failed"
    error.providerId = providerId
    error.operation = operation
    credHide(error, "credential", credCopy(credential))
    if (credPresent(cause)) credHide(error, "cause", cause)
    return error
}

internal fun credSignal(signal: dynamic): dynamic =
    if (credMissing(signal)) js("new AbortController().signal") else signal

/** In-memory runtime API keys. Values never go to the persistent store. */
internal class JsCredentialOverrides {
    private val values = linkedMapOf<String, String>()

    fun has(providerId: String): Boolean = values.containsKey(providerId)

    fun set(providerId: String, apiKey: String) {
        values[providerId] = apiKey
    }

    fun remove(providerId: String) {
        values.remove(providerId)
    }

    fun get(providerId: String): String? = values[providerId]

    fun ids(): List<String> = values.keys.toList()
}

/** Tracks store writes that have started and are not yet committed or failed. */
internal class JsCredentialPending {
    private val pending = mutableListOf<Promise<dynamic>>()

    fun track(mutation: Promise<dynamic>) {
        pending.add(mutation)
        mutation.then<dynamic>({
            pending.remove(mutation)
            undefined
        }, {
            pending.remove(mutation)
            undefined
        })
    }

    fun snapshot(): List<Promise<dynamic>> = pending.toList()

    suspend fun settled() {
        val writes = pending.toList()
        for (item in writes) credAwait(item.catch { undefined })
    }
}

/** Injected credential store overlay. Runtime keys stay in memory and never touch disk. */
internal class JsCredentialSession(store: dynamic) {
    val store: dynamic = store
    val enabled: Boolean = credPresent(store)
    private val overrides = JsCredentialOverrides()
    private val pending = JsCredentialPending()

    init {
        if (enabled) {
            require(jsTypeOf(store.read) == "function") { "Credential store must provide read" }
            require(jsTypeOf(store.list) == "function") { "Credential store must provide list" }
            require(jsTypeOf(store.modify) == "function") { "Credential store must provide modify" }
            require(jsTypeOf(store.delete) == "function") { "Credential store must provide delete" }
        }
    }

    fun hasRuntimeApiKey(providerId: String): Boolean = overrides.has(providerId)

    fun setRuntimeApiKey(providerId: String, apiKey: String) {
        overrides.set(providerId, apiKey)
    }

    fun removeRuntimeApiKey(providerId: String) {
        overrides.remove(providerId)
    }

    suspend fun read(providerId: String, signal: dynamic): dynamic {
        credAbort(signal)
        val overlay = overrides.get(providerId)
        // Empty runtime keys are stored but unused, matching RuntimeCredentials.read.
        if (!overlay.isNullOrEmpty()) return json("type" to "api_key", "key" to overlay)
        if (!enabled) return undefined
        try {
            return credCopy(credAwait(store.read(providerId, json("signal" to signal))))
        } catch (error: Throwable) {
            credAbort(signal)
            throw Exception("Credential store read failed for $providerId", error)
        } catch (error: dynamic) {
            credAbort(signal)
            throw Exception("Credential store read failed for $providerId")
        }
    }

    suspend fun list(signal: dynamic): Array<dynamic> {
        credAbort(signal)
        val entries = linkedMapOf<String, dynamic>()
        if (enabled) {
            val listed: dynamic = credAwait(store.list(json("signal" to signal)))
            if (credPresent(listed)) {
                val items: Array<dynamic> = listed.unsafeCast<Array<dynamic>>()
                for (item in items) {
                    val id = item?.providerId as? String ?: continue
                    entries[id] = json("providerId" to id, "type" to item.type)
                }
            }
        }
        for (id in overrides.ids()) entries[id] = json("providerId" to id, "type" to "api_key")
        return entries.values.toTypedArray()
    }

    suspend fun delete(providerId: String, signal: dynamic) {
        credAbort(signal)
        if (enabled) {
            try {
                credAwait(store.delete(providerId, json("signal" to signal)))
            } catch (error: Throwable) {
                credAbort(signal)
                throw Exception("Credential store delete failed for $providerId", error)
            } catch (error: dynamic) {
                credAbort(signal)
                throw Exception("Credential store delete failed for $providerId")
            }
        }
        overrides.remove(providerId)
    }

    suspend fun persistLogin(providerId: String, credential: dynamic, signal: dynamic): dynamic {
        credAbort(signal)
        require(enabled) { "Model runtime login is not supported" }
        var started = false
        val updater: (dynamic) -> dynamic = {
            started = true
            credential
        }
        val mutation: Promise<dynamic> = Promise.resolve(store.modify(providerId, updater, json("signal" to signal)))
        track(mutation)
        mutation.catch { undefined }
        waitCommitted(mutation, signal) { started }
        return credCopy(credAwait(mutation) ?: credential)
    }

    suspend fun refreshOAuth(providerId: String, oauth: dynamic, signal: dynamic, expired: (dynamic) -> Boolean): dynamic {
        if (!enabled) return undefined
        val lock = js("new AbortController()")
        val cancel: () -> Unit = { lock.abort(signal?.reason) }
        if (credPresent(signal)) {
            signal.addEventListener("abort", cancel, json("once" to true))
            if (signal.aborted == true) cancel()
        }
        try {
            val updater: (dynamic) -> Promise<dynamic> = { current ->
                if (credPresent(signal)) signal.removeEventListener("abort", cancel)
                credAbort(signal)
                startPromise {
                    if (current?.type != "oauth") return@startPromise undefined
                    if (!expired(current)) return@startPromise undefined
                    val timeout: dynamic = js("typeof AbortSignal !== 'undefined' && AbortSignal.timeout")
                    val refreshSignal = if (jsTypeOf(timeout) == "function") timeout(15000) else js("new AbortController().signal")
                    val refreshed: dynamic = credAwait(oauth.refresh.call(oauth, current, refreshSignal))
                    if (credMissing(refreshed)) current else {
                        val next: dynamic = js("Object").assign(json(), refreshed)
                        next.type = "oauth"
                        next
                    }
                }
            }
            val mutation: Promise<dynamic> = Promise.resolve(store.modify(providerId, updater, json("signal" to lock.signal)))
            track(mutation)
            mutation.catch { undefined }
            val post: dynamic = credAwait(mutation)
            return if (post?.type == "oauth") credCopy(post) else undefined
        } finally {
            if (credPresent(signal)) signal.removeEventListener("abort", cancel)
        }
    }

    suspend fun settled() {
        pending.settled()
    }

    private fun track(mutation: Promise<dynamic>) {
        pending.track(mutation)
    }

    private suspend fun waitCommitted(mutation: Promise<dynamic>, signal: dynamic, started: () -> Boolean) {
        if (credMissing(signal)) {
            credAwait(mutation)
            return
        }
        val outcome: dynamic = Promise<dynamic> { resolveGate, rejectGate ->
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
                if (!started()) fail(credAbortReason(signal))
            }
            signal.addEventListener("abort", onAbort, json("once" to true))
            mutation.then<dynamic>({ value ->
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
        try {
            credAwait(outcome)
        } catch (error: Throwable) {
            if (!started()) {
                credAbort(signal)
                throw error
            }
            credAwait(mutation)
        } catch (error: dynamic) {
            if (!started()) credThrow(error)
            credAwait(mutation)
        }
        credAwait(mutation)
    }
}

internal fun oauthExpired(credential: dynamic, minValidityMs: Int = 5 * 60 * 1000): Boolean {
    val expires = (credential?.expires as? Number)?.toDouble() ?: 0.0
    return Date.now() + minValidityMs >= expires
}

/** Catalog refresh treats a token as expired only after its stored expiry instant. */
internal fun oauthCatalogExpired(credential: dynamic): Boolean {
    val expires = (credential?.expires as? Number)?.toDouble() ?: 0.0
    return Date.now() >= expires
}
