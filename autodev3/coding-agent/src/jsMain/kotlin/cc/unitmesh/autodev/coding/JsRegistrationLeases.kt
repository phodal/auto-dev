package cc.unitmesh.autodev.coding

internal data class RegistrationKey(val provider: String, val virtualId: String? = null)

internal class RegistrationSnapshot(
    val native: dynamic = null,
    val config: dynamic = null,
    val definition: dynamic = null,
) {
    fun same(other: RegistrationSnapshot): Boolean =
        native === other.native && config === other.config && definition === other.definition
}

private fun JsModelRuntime.snapshot(key: RegistrationKey): RegistrationSnapshot? {
    val modelId = key.virtualId
    if (modelId == null) return peekProviderLease(key.provider)
    val definition = peekVirtualLease(key.provider, modelId) ?: return null
    return RegistrationSnapshot(definition = definition)
}

private fun JsModelRuntime.restore(key: RegistrationKey, outcome: RegistrationLeases.Outcome<RegistrationSnapshot>) {
    if (!outcome.restore || leaseClosed()) return
    val previous = outcome.payload
    if (key.virtualId == null) {
        restoreProviderLease(key.provider, previous?.native, previous?.config)
    } else {
        restoreVirtualLease(key.provider, key.virtualId, previous?.definition)
    }
}

internal fun bindRegistrationGeneration(runtime: dynamic, state: dynamic) {
    val owned = runtime as? JsModelRuntime ?: return
    val generation = extensionRuntimeOrNull(state) ?: return
    generation.leaseRuntime = owned
}

internal fun releaseRegistrationGeneration(runtime: dynamic, state: dynamic) {
    val owned = runtime as? JsModelRuntime ?: return
    if (owned.leaseClosed() || state == null) return
    for ((key, outcome) in owned.registrationLeases.release(state, owned::snapshot)) {
        owned.restore(key, outcome)
    }
}

private inline fun register(runtime: dynamic, state: dynamic, key: RegistrationKey, action: () -> Unit) {
    val owned = runtime as? JsModelRuntime
    if (owned == null || state == null) return action()
    val previous = owned.snapshot(key)
    action()
    val payload = owned.snapshot(key) ?: return
    owned.registrationLeases.install(key, state, payload, previous)
}

internal fun leasedRegisterProvider(runtime: dynamic, state: dynamic, first: dynamic, second: dynamic) {
    val id = first as? String ?: first?.id as? String ?: ""
    register(runtime, state, RegistrationKey(id)) { runtime.registerProvider(first, second) }
}

internal fun leasedRegisterNativeProvider(runtime: dynamic, state: dynamic, provider: dynamic) {
    register(runtime, state, RegistrationKey(provider?.id as? String ?: "")) {
        runtime.registerNativeProvider(provider)
    }
}

internal fun leasedRegisterVirtualModel(runtime: dynamic, state: dynamic, definition: dynamic) {
    val key = RegistrationKey(definition?.provider as? String ?: "", definition?.id as? String ?: "")
    register(runtime, state, key) { runtime.registerVirtualModel(definition) }
}

private inline fun unregister(runtime: dynamic, state: dynamic, key: RegistrationKey, action: () -> Unit) {
    val owned = runtime as? JsModelRuntime
    if (owned == null || state == null || !owned.registrationLeases.holds(key, state)) return action()
    owned.restore(key, owned.registrationLeases.releaseKey(key, state, owned.snapshot(key)))
}

internal fun leasedUnregisterProvider(runtime: dynamic, state: dynamic, name: String) {
    unregister(runtime, state, RegistrationKey(name)) { runtime.unregisterProvider(name) }
}

internal fun leasedUnregisterVirtualModel(runtime: dynamic, state: dynamic, provider: String, id: String) {
    unregister(runtime, state, RegistrationKey(provider, id)) { runtime.unregisterVirtualModel(provider, id) }
}
