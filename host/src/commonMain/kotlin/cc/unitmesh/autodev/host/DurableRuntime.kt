package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.durable.DocumentRef
import cc.unitmesh.autodev.durable.DurableStore
import cc.unitmesh.autodev.durable.DurableTaskCoordinator
import cc.unitmesh.autodev.durable.SessionLease
import cc.unitmesh.autodev.durable.StoreTaskRunner

const val STABLE_OPERATION_ATTEMPT = "durable"

internal fun managedSpec(sessionId: String) = DocumentRef("session-spec-v1", sessionId, "current")

suspend fun DurableStore.isManagedSession(sessionId: String) = readDocument(sessionId, managedSpec(sessionId)) != null

/** Optional durable control plane attached to a host session. */
class DurableRuntime(
    val store: DurableStore,
    val lease: SessionLease,
    val runner: DurableTaskCoordinator = StoreTaskRunner(store),
) {
    val sessionId get() = lease.sessionId
    internal var supervisedRequest: String? = null
        private set
    internal var cancelRequested: (suspend () -> Boolean)? = null

    internal fun forDelivery(requestId: String) = apply {
        check(supervisedRequest == null)
        supervisedRequest = requestId
    }
}
