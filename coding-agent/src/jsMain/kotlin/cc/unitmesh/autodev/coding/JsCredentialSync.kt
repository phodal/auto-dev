package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.startPromise
import kotlin.js.Promise
import kotlin.js.json
import kotlinx.coroutines.CompletableDeferred

/** Per-provider credential queue. Same provider is serial; different providers run together. */
internal class JsCredentialSync(
    private val session: JsCredentialSession,
    private val lifetime: dynamic,
    private val publications: JsModelPublications,
    private val lookup: (String) -> JsRuntimeProvider?,
    private val localSync: suspend (String, dynamic) -> Unit,
) {
    private val chains = mutableMapOf<String, Promise<dynamic>>()
    private val refreshControllers = mutableMapOf<String, dynamic>()
    private val refreshGenerations = mutableMapOf<String, Int>()

    fun login(providerId: String, type: dynamic, interaction: dynamic, options: dynamic): Promise<dynamic> {
        if (!session.enabled) return Promise.reject(Exception("Model runtime login is not supported"))
        val signal = combine(interaction?.signal)
        return enqueue(providerId, signal) {
            val record = lookup(providerId) ?: error("Unknown provider: $providerId")
            val credential = record.login(type, interaction, options, signal)
            session.persistLogin(providerId, credential, signal)
            synchronize(providerId, "login", credential, signal)
            credCopy(credential)
        }
    }

    fun logout(providerId: String, options: dynamic): Promise<dynamic> {
        if (!session.enabled) return Promise.reject(Exception("Model runtime logout is not supported"))
        val signal = combine(options?.signal)
        return enqueue(providerId, signal) {
            session.delete(providerId, signal)
            synchronize(providerId, "logout", undefined, signal)
            undefined
        }
    }

    fun setRuntimeApiKey(providerId: String, apiKey: String, options: dynamic): Promise<dynamic> {
        val signal = combine(options?.signal)
        return enqueue(providerId, signal) {
            session.setRuntimeApiKey(providerId, apiKey)
            synchronize(providerId, "setRuntimeApiKey", json("type" to "api_key", "key" to apiKey), signal)
            undefined
        }
    }

    fun removeRuntimeApiKey(providerId: String, options: dynamic): Promise<dynamic> {
        val signal = combine(options?.signal)
        return enqueue(providerId, signal) {
            session.removeRuntimeApiKey(providerId)
            synchronize(providerId, "removeRuntimeApiKey", undefined, signal)
            undefined
        }
    }

    suspend fun refreshModels(
        records: List<JsRuntimeProvider>,
        allowNetwork: Boolean,
        signal: dynamic,
        publish: (String, Int, dynamic, dynamic) -> Promise<dynamic>,
    ): dynamic {
        val errors: dynamic = js("new Map()")
        if (signal?.aborted == true) return errors
        val jobs = mutableListOf<Promise<dynamic>>()
        for (record in records) {
            if (!record.hasRefresh()) continue
            jobs.add(startPromise {
                refreshOne(record, allowNetwork, signal, errors, publish)
                undefined
            })
        }
        for (job in jobs) {
            try {
                resolveMaybeAbort(job, signal)
            } catch (_: Throwable) {
            } catch (_: dynamic) {
            }
        }
        return errors
    }

    fun abortRefreshes() {
        val ids = linkedSetOf<String>()
        ids.addAll(refreshControllers.keys)
        ids.addAll(refreshGenerations.keys)
        for (id in ids) invalidateRefresh(id)
    }

    fun invalidateRefresh(providerId: String) {
        refreshGenerations[providerId] = (refreshGenerations[providerId] ?: 0) + 1
        val previous = refreshControllers.remove(providerId)
        previous?.abort()
    }

    fun refreshGeneration(providerId: String): Int = refreshGenerations[providerId] ?: 0

    private suspend fun refreshOne(
        record: JsRuntimeProvider,
        allowNetwork: Boolean,
        caller: dynamic,
        errors: dynamic,
        publish: (String, Int, dynamic, dynamic) -> Promise<dynamic>,
    ) {
        invalidateRefresh(record.id)
        val generation = refreshGeneration(record.id)
        val controller: dynamic = js("new AbortController()")
        refreshControllers[record.id] = controller
        val signal = combineSignals(caller, controller.signal)
        val operation = startPromise {
            val credential = session.read(record.id, signal)
            record.refreshCatalog(credential, false, generation, signal, publish, publications.stored(record.id, signal))
            if (!allowNetwork || signal.aborted == true) return@startPromise undefined
            val network = resolveNetworkRefresh(record, credential, signal)
            if (credMissing(network)) return@startPromise undefined
            record.refreshCatalog(network.credential, true, generation, signal, publish, publications.stored(record.id, signal))
            undefined
        }
        try {
            resolveMaybeAbort(operation, signal)
        } catch (error: Throwable) {
            if (signal.aborted != true) errors.set(record.id, error)
        } catch (error: dynamic) {
            if (signal.aborted != true) errors.set(record.id, error)
        } finally {
            if (refreshControllers[record.id] === controller) refreshControllers.remove(record.id)
        }
    }

    /** Network catalog auth: refresh expired OAuth only when this provider needs the credential. */
    private suspend fun resolveNetworkRefresh(record: JsRuntimeProvider, stored: dynamic, signal: dynamic): dynamic {
        if (record.configuredCatalogAuth()) {
            return if (record.catalogAuthReady(signal, stored)) json() else undefined
        }
        val credential = resolveRefreshCredential(record, stored, signal)
        return if (credMissing(credential)) undefined else json("credential" to credential)
    }

    private suspend fun resolveRefreshCredential(record: JsRuntimeProvider, stored: dynamic, signal: dynamic): dynamic {
        if (stored?.type == "oauth") {
            val oauth = record.catalogOAuth()
            if (credMissing(oauth)) return undefined
            if (!oauthCatalogExpired(stored)) return stored
            if (signal?.aborted == true) return undefined
            // A started refresh ignores later cancellation so a spent refresh token is still saved.
            return session.refreshOAuth(record.id, oauth, signal) { current -> oauthCatalogExpired(current) }
        }
        return record.catalogApiKeyCredential(stored, signal)
    }

    private suspend fun synchronize(providerId: String, operation: String, credential: dynamic, signal: dynamic) {
        try {
            credAbort(signal)
            localSync(providerId, signal)
        } catch (cause: Throwable) {
            credThrow(credSyncError(providerId, operation, credential, cause))
        } catch (cause: dynamic) {
            credThrow(credSyncError(providerId, operation, credential, cause))
        }
    }

    private fun enqueue(providerId: String, signal: dynamic, task: suspend () -> dynamic): Promise<dynamic> {
        val previous = chains[providerId] ?: Promise.resolve<dynamic>(undefined)
        val started = CompletableDeferred<Unit>()
        val operation = startPromise {
            credAwait(previous.catch { undefined })
            credAbort(signal)
            started.complete(Unit)
            task()
        }
        operation.catch { error ->
            if (!started.isCompleted) started.completeExceptionally(
                if (error is Throwable) error else IllegalStateException(js("String")(error) as String),
            )
            undefined
        }
        val tail = operation.catch { undefined }
        chains[providerId] = tail
        tail.then {
            if (chains[providerId] === tail) chains.remove(providerId)
            undefined
        }
        return startPromise {
            try {
                waitStarted(started, signal)
                credAwait(operation)
            } catch (error: Throwable) {
                operation.catch { undefined }
                throw error
            } catch (error: dynamic) {
                operation.catch { undefined }
                credThrow(error)
            }
        }
    }

    private suspend fun waitStarted(started: CompletableDeferred<Unit>, signal: dynamic) {
        if (started.isCompleted) {
            started.await()
            return
        }
        val gate: Promise<dynamic> = Promise { resolveGate, rejectGate ->
            started.invokeOnCompletion { error ->
                if (error == null) resolveGate(undefined) else rejectGate(error)
            }
            if (credPresent(signal)) {
                val onAbort: () -> Unit = {
                    if (!started.isCompleted) rejectGate(credAbortReason(signal))
                }
                signal.addEventListener("abort", onAbort, json("once" to true))
                if (signal.aborted == true) onAbort()
            }
        }
        credAwait(gate)
        started.await()
    }

    private fun combine(signal: dynamic): dynamic = combineSignals(signal, lifetime.signal)

    private fun combineSignals(signal: dynamic, extra: dynamic): dynamic {
        if (credMissing(signal)) return extra
        val any = js("AbortSignal").any
        return if (jsTypeOf(any) == "function") any.call(js("AbortSignal"), js("Array").of(signal, extra)) else signal
    }
}
