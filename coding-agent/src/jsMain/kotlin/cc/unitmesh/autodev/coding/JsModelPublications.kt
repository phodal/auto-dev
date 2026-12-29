package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.startPromise
import kotlin.js.Promise
import kotlin.js.json

/** Injected catalog store plus per-provider publication queue. Disk stores stay unused. */
internal class JsModelPublications(store: dynamic) {
    private val store: dynamic = modelsStoreOf(store)
    private val chains = mutableMapOf<String, Promise<dynamic>>()

    fun publish(
        providerId: String,
        generation: Int,
        signal: dynamic,
        publication: dynamic,
        currentGeneration: () -> Int,
        onCommit: () -> Unit,
    ): Promise<dynamic> {
        val previous = chains[providerId] ?: Promise.resolve<dynamic>(undefined)
        val queued = startPromise {
            credAwait(previous.catch { undefined })
            commit(providerId, generation, signal, publication, currentGeneration, onCommit)
        }
        val tail = queued.catch { undefined }
        chains[providerId] = tail
        tail.then {
            if (chains[providerId] === tail) chains.remove(providerId)
            undefined
        }
        return startPromise { resolveMaybeAbort(queued, signal) }
    }

    suspend fun stored(providerId: String, signal: dynamic): dynamic {
        credAbort(signal)
        val entry = credAwait(store.read(providerId, json("signal" to signal)))
        credAbort(signal)
        if (credMissing(entry)) return undefined
        return knownStored(cloneEntry(entry))
    }

    private suspend fun commit(
        providerId: String,
        generation: Int,
        signal: dynamic,
        publication: dynamic,
        currentGeneration: () -> Int,
        onCommit: () -> Unit,
    ): Boolean {
        if (stale(generation, signal, currentGeneration)) return false
        persist(providerId, publication, signal)
        if (stale(generation, signal, currentGeneration)) return false
        val update = publication?.update
        if (jsTypeOf(update) == "function") update.call(publication)
        onCommit()
        return true
    }

    private suspend fun persist(providerId: String, publication: dynamic, signal: dynamic) {
        if (credMissing(publication) || jsTypeOf(publication.persist) == "undefined") return
        val options = json("signal" to signal)
        if (publication.persist == null) {
            credAwait(store.delete(providerId, options))
            return
        }
        credAwait(store.write(providerId, cloneEntry(publication.persist), options))
    }

    private fun stale(
        generation: Int,
        signal: dynamic,
        currentGeneration: () -> Int,
    ): Boolean = signal?.aborted == true || currentGeneration() != generation
}

internal fun modelsStoreOf(store: dynamic): dynamic {
    if (credMissing(store)) return memoryModelsStore()
    require(jsTypeOf(store.read) == "function") { "Models store must provide read" }
    require(jsTypeOf(store.write) == "function") { "Models store must provide write" }
    require(jsTypeOf(store.delete) == "function") { "Models store must provide delete" }
    return store
}

internal fun memoryModelsStore(): dynamic {
    val entries: dynamic = js("new Map()")
    return json(
        "read" to { providerId: String, options: dynamic ->
            startPromise {
                credAbort(options?.signal)
                val entry = entries.get(providerId)
                if (credMissing(entry)) undefined else cloneEntry(entry)
            }
        },
        "write" to { providerId: String, entry: dynamic, options: dynamic ->
            startPromise {
                credAbort(options?.signal)
                entries.set(providerId, cloneEntry(entry))
                undefined
            }
        },
        "delete" to { providerId: String, options: dynamic ->
            startPromise {
                credAbort(options?.signal)
                entries.delete(providerId)
                undefined
            }
        },
    )
}

internal fun cloneEntry(entry: dynamic): dynamic = js("structuredClone")(entry)

internal fun knownStored(entry: dynamic): dynamic {
    val models = entry?.models
    if (models == null || js("Array").isArray(models) != true) return entry
    val kept = mutableListOf<dynamic>()
    val items: Array<dynamic> = models.unsafeCast<Array<dynamic>>()
    for (model in items) {
        val type = model?.type
        val name = if (type == null || jsTypeOf(type) == "undefined") "chat" else type as? String
        if (name == "chat" || name == "image" || name == "classifier") kept.add(model)
    }
    entry.models = kept.toTypedArray()
    return entry
}
