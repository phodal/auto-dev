package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.durable.DurableTransaction
import cc.unitmesh.autodev.durable.ReplayPolicy
import cc.unitmesh.autodev.durable.TaskKind
import cc.unitmesh.autodev.durable.TaskRecord
import cc.unitmesh.autodev.durable.TaskStatus
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

private fun TaskRecord.recoverableModel() = kind == TaskKind.MODEL_REQUEST && !background &&
    status == TaskStatus.REQUESTED && replay == ReplayPolicy.SAFE && ownerTaskId != null

/** Reuse only an unfinished dispatch at this exact journal boundary. A terminal task is immutable. */
internal fun DurableRuntime.modelStream(
    stream: ModelStream,
    purpose: String,
    owner: () -> String,
    leaf: () -> String?,
): ModelStream = ModelStream { request, emit ->
    // Tool transport failures can be converted to error messages by the agent loop. Stop before
    // another model request can propose a replacement effect under a different operation id.
    if (supervisedRequest != null && cancelRequested?.invoke() == true) {
        throw kotlinx.coroutines.CancellationException("Supervised run cancelled")
    }
    if (supervisedRequest != null && store.hasBlockingUnconfirmedReceipt(sessionId)) {
        throw SubmissionConflict("Unconfirmed operation requires reconciliation")
    }
    val attempt = owner()
    val step = buildJsonObject {
        put("purpose", purpose)
        put("leafId", leaf())
        put("provider", request.model.provider)
        put("model", request.model.id)
    }
    // A turn and a compaction can have the same context size. Even equal branch depths are unrelated.
    val pending = store.unfinishedTasks(sessionId).filter {
        it.recoverableModel() && it.ownerTaskId == attempt && it.checkpoint["step"] == step
    }
    check(pending.size <= 1) { "Ambiguous model dispatch" }
    val previous = pending.singleOrNull()
    val number = previous?.let { checkNotNull((it.checkpoint["attemptNo"] as? JsonPrimitive)?.intOrNull) } ?: 0
    val checkpoint = buildJsonObject {
        put("step", step)
        put("messages", request.messages.size)
        put("generation", lease.token.value)
        put("attemptNo", number + 1)
    }
    val taskId = previous?.id ?: durableModelTaskId()
    if (previous == null) runner.enqueue(lease, TaskRecord(
        id = taskId, sessionId = sessionId, kind = TaskKind.MODEL_REQUEST, ownerTaskId = attempt,
        replay = ReplayPolicy.SAFE, checkpoint = checkpoint, status = TaskStatus.REQUESTED,
    ))
    checkNotNull(runner.claim(lease, taskId)) { "Model task was claimed by another writer" }
    if (previous != null) runner.checkpoint(lease, taskId, checkpoint)
    try {
        stream.stream(request, emit).also {
            runner.complete(lease, taskId, JsonObject(checkpoint + ("done" to JsonPrimitive(true))))
        }
    } catch (failure: Throwable) {
        if (supervisedRequest == null || currentCoroutineContext().isActive) {
            runner.interrupt(lease, taskId, JsonObject(checkpoint + ("error" to JsonPrimitive(failure.message ?: "interrupted"))))
        }
        throw failure
    }
}

/** A completed submission and its completed owner must agree in this very transaction. */
internal fun DurableTransaction.retireSupersededModels(requestId: String, attempt: String) {
    val parent = task(attempt) ?: return
    if (parent.kind != TaskKind.EXTENSION || parent.status != TaskStatus.COMPLETED ||
        parent.checkpoint.string("attempt") != attempt) return
    val recordedRequest = parent.checkpoint.string("requestId")
    if (recordedRequest != null && recordedRequest != requestId) return
    val archived = submission(requestId) ?: return
    if (archived.string("requestId") != requestId || archived.string("attemptId") != attempt ||
        archived.string("status") != "completed") return
    for (old in activeTasks()) {
        if (old.ownerTaskId == attempt && old.recoverableModel()) putTask(old.copy(status = TaskStatus.INTERRUPTED))
    }
}

/** Repair legacy rows without replaying a prompt or changing the selected branch. */
internal suspend fun DurableRuntime.reconcileCompletedModels() {
    val owners = store.unfinishedTasks(sessionId).filter { it.recoverableModel() }.mapNotNull { it.ownerTaskId }.distinct()
    for (attempt in owners) {
        val parent = store.lookupTask(sessionId, attempt) ?: continue
        if (parent.status != TaskStatus.COMPLETED) continue
        val requestId = parent.checkpoint.string("requestId") ?: store.requestIdForAttempt(sessionId, attempt) ?: continue
        store.commit(lease) { retireSupersededModels(requestId, attempt) }
    }
}
