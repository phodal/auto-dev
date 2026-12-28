package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.durable.DurableStore
import cc.unitmesh.autodev.durable.SessionLease
import cc.unitmesh.autodev.durable.StoreTaskRunner

const val STABLE_OPERATION_ATTEMPT = "durable"

/** Optional durable control plane attached to a host session. */
class DurableRuntime(
    val store: DurableStore,
    val lease: SessionLease,
    val runner: StoreTaskRunner = StoreTaskRunner(store),
) {
    val sessionId get() = lease.sessionId
}
