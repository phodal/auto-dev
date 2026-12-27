package cc.unitmesh.autodev.durable

import kotlinx.serialization.json.JsonObject

/** Persists task checkpoints and cancels owned children when a parent stops. */
class StoreTaskRunner(
    private val store: DurableStore,
) : DurableTaskRunner, HookMemoStore, DocumentStore {
    override suspend fun resumeUnfinished(lease: SessionLease) {
        for (task in store.unfinishedTasks(lease.sessionId)) {
            val next = when {
                task.replay == ReplayPolicy.SAFE -> task.copy(status = TaskStatus.REQUESTED)
                else -> task.copy(status = TaskStatus.INTERRUPTED)
            }
            store.commit(lease) { putTask(next) }
        }
    }

    override suspend fun checkpoint(lease: SessionLease, taskId: String, checkpoint: JsonObject) {
        val current = store.unfinishedTasks(lease.sessionId).firstOrNull { it.id == taskId }
            ?: return
        store.commit(lease) { putTask(current.copy(checkpoint = checkpoint, status = TaskStatus.RUNNING)) }
    }

    suspend fun cancelTree(lease: SessionLease, taskId: String, includeBackground: Boolean = false) {
        val open = store.unfinishedTasks(lease.sessionId)
        val children = open.filter { it.ownerTaskId == taskId && (includeBackground || !it.background) }
        for (child in children) cancelTree(lease, child.id, includeBackground)
        open.firstOrNull { it.id == taskId }?.let { task ->
            if (includeBackground || !task.background) {
                store.commit(lease) { putTask(task.copy(status = TaskStatus.CANCELLED)) }
            }
        }
    }

    override suspend fun get(sessionId: String, key: MemoKey) = store.getMemo(sessionId, key)

    override suspend fun putIfAbsent(lease: SessionLease, key: MemoKey, value: JsonObject): JsonObject {
        store.getMemo(lease.sessionId, key)?.let { return it }
        store.commit(lease) { putMemo(key, value) }
        return store.getMemo(lease.sessionId, key) ?: value
    }

    override suspend fun read(sessionId: String, ref: DocumentRef) = store.readDocument(sessionId, ref)
}
