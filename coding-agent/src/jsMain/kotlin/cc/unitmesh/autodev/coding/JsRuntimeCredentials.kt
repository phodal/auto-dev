@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import kotlin.js.Promise
import kotlin.js.json

// Invoke the host before returning, matching JavaScript async method timing.
private fun credentialOperation(block: () -> dynamic): Promise<dynamic> = try {
    Promise.resolve<dynamic>(block())
} catch (failure: dynamic) {
    Promise.reject(failure)
}

private fun credOptionAbort(options: dynamic) {
    val signal = if (credMissing(options)) undefined else options.signal
    if (credPresent(signal)) signal.throwIfAborted()
}

/**
 * Public credential overlay matching Pi RuntimeCredentials.
 * Runtime keys stay in this instance and never write through to the store.
 */
@JsExport
class JsRuntimeCredentials(private val store: dynamic) {
    private val overrides = JsCredentialOverrides()
    private val pending = JsCredentialPending()

    fun setRuntimeApiKey(providerId: String, apiKey: String) {
        overrides.set(providerId, apiKey)
    }

    fun removeRuntimeApiKey(providerId: String) {
        overrides.remove(providerId)
    }

    fun hasRuntimeApiKey(providerId: String): Boolean = overrides.has(providerId)

    fun read(providerId: String, options: dynamic = undefined): Promise<dynamic> =
        credentialOperation {
            credOptionAbort(options)
            val key = overrides.get(providerId)
            if (key != null && key.isNotEmpty()) json("type" to "api_key", "key" to key)
            else store.read(providerId, options)
        }

    fun list(options: dynamic = undefined): Promise<dynamic> =
        credentialOperation {
            store.list(options)
        }.then<dynamic> { listed ->
            credOptionAbort(options)
            val entries = linkedMapOf<String, dynamic>()
            for (item in listed.unsafeCast<Array<dynamic>>()) entries[item.providerId as String] = item
            for (id in overrides.ids()) {
                entries[id] = json("providerId" to id, "type" to "api_key")
            }
            entries.values.toTypedArray()
        }

    fun modify(providerId: String, fn: dynamic, options: dynamic = undefined): Promise<dynamic> {
        val modification = store.modify(providerId, fn, options).unsafeCast<Promise<dynamic>>()
        pending.track(modification)
        return modification
    }

    fun settled(): Promise<dynamic> {
        val items = pending.snapshot().map { item -> item.catch<dynamic> { undefined } }.toTypedArray()
        return js("Promise").all(items).unsafeCast<Promise<dynamic>>().then<dynamic> { undefined }
    }

    fun delete(providerId: String, options: dynamic = undefined): Promise<dynamic> =
        credentialOperation {
            credOptionAbort(options)
            store.delete(providerId, options)
        }.then<dynamic> {
            overrides.remove(providerId)
            undefined
        }
}
