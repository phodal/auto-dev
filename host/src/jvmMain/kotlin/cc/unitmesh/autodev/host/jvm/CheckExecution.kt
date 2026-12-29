package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.durable.*
import cc.unitmesh.autodev.host.*
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.deleteRecursively

/** Trusted host adapter, never a model tool. Implementations must stop their process on cancellation. */
interface CheckRunner {
    val name: String
    val command: List<String>
    suspend fun execute(snapshot: Path): CheckResult
}

internal const val CHECK_TOOL = "autodev.check"
internal fun checkRef(session: String, task: String) = DocumentRef("execution-evidence", session, task)
internal fun String.checkDigest() = MessageDigest.getInstance("SHA-256").digest(encodeToByteArray()).toHexString()
internal fun DurableStore.checkBackend() = when (this) {
    is SqliteDurableStore -> "sqlite"
    is MemoryDurableStore -> "memory"
    else -> javaClass.name
}

internal fun ExecutionBinding.checkOperation(attempt: String, task: String, name: String, command: List<String>) = Operation(
    this, OperationKey(sessionId, attempt, task), CHECK_TOOL, "1", Effect.PROCESS,
    buildJsonObject { put("runner", name); put("command", Json.encodeToJsonElement(command)) },
)

internal fun Operation.checkIntent(invocation: CheckInvocation) =
    JsonObject(intentRecord() + ("check" to Json.encodeToJsonElement(invocation)))

internal fun ExecutionEvidence.outcome() = buildJsonObject {
    put("evidence", invocation.taskId)
    put("evidenceSha256", canonicalJson(Json.encodeToJsonElement(this@outcome)).toString().checkDigest())
    put("sha256", report.sha256)
}

/** Resolve only the receipt's own evidence. A valid document alone cannot establish completion. */
internal suspend fun DurableStore.readCheckEvidence(binding: ExecutionBinding, receipt: DurableReceipt): ExecutionEvidence? {
    val task = lookupTask(binding.sessionId, receipt.callId) ?: return null
    if (task.status != TaskStatus.COMPLETED || task.kind != TaskKind.TOOL_CALL || task.checkpoint != receipt.result) return null
    val document = readDocument(binding.sessionId, checkRef(binding.sessionId, task.id)) ?: return null
    val evidence = try { Json.decodeFromJsonElement<ExecutionEvidence>(document) } catch (_: IllegalArgumentException) { return null }
    val call = evidence.invocation
    if (call.sessionId != binding.sessionId || call.taskId != task.id || call.attemptId != receipt.attemptId ||
        call.callId != receipt.callId || call.workspace != binding.workspace || call.target != binding.target ||
        call.backend != checkBackend() || call.source != "host" || call.ordinal < 1) return null
    val operation = binding.checkOperation(call.attemptId, task.id, call.runner, call.command)
    if (receipt.signature != operation.receiptSignature() || receipt.intent != operation.checkIntent(call)) return null
    return evidence.takeIf { receipt.result == it.outcome() }
}

/** Reserve before dispatch. A lost result or cancellation keeps the reservation, even across a new request ID. */
@OptIn(kotlin.io.path.ExperimentalPathApi::class)
suspend fun DurableSession.executeCheck(
    requestId: String,
    reports: CheckReports,
    authorizer: Authorizer,
    runner: CheckRunner,
): ExecutionEvidence = withContext(Dispatchers.IO) {
    require(binding.target == "local-jvm") { "Checks require a local JVM session" }
    require(requestId.isNotBlank()) { "Missing check request ID" }
    val sessionId = binding.sessionId
    val digest = requestId.checkDigest()
    val taskId = "check:$digest"
    val attemptId = "check-attempt:$digest"
    val name = runner.name
    val command = runner.command.toList()
    val operation = binding.checkOperation(attemptId, taskId, name, command)
    when (val permission = authorizer.authorize(operation)) {
        Permission.Allow -> Unit
        is Permission.Deny -> error(permission.reason.ifBlank { "Permission denied" })
    }
    checkLease()
    val signature = operation.receiptSignature()
    store.lookupReceipt(sessionId, attemptId, taskId)?.let { receipt ->
        require(receipt.signature == signature) { "Check request was already used with different arguments" }
        val existing = checkNotNull(store.readCheckEvidence(binding, receipt)) { "Check outcome unknown or unavailable" }
        check(reports.valid(existing)) { "Previous check report unavailable" }
        return@withContext existing
    }
    val pendingRef = DocumentRef("check-pending", sessionId, signature.checkDigest())
    val orderRef = DocumentRef("check-order", sessionId, "latest")
    val coordinator = StoreTaskRunner(store)
    val workspace = Path.of(binding.workspace)
    reports.requireOutside(workspace)
    val snapshot = Files.createTempDirectory("autodev-check-").toRealPath()
    try {
        val artifact = GitCheckInputs.copy(workspace, snapshot)
        ensureActive()
        val invocation = store.commit(lease) {
            check(task(taskId) == null) { "Check request was already used" }
            check(document(pendingRef) == null) { "Previous check outcome unknown or still running" }
            val previous = document(orderRef)?.getValue("ordinal")?.jsonPrimitive?.long ?: 0L
            val call = CheckInvocation(
                sessionId, taskId, attemptId, taskId, binding.workspace, binding.target, store.checkBackend(), "host",
                artifact, name, command, System.currentTimeMillis(), Math.incrementExact(previous),
            )
            val intent = operation.checkIntent(call)
            putDocument(orderRef, buildJsonObject { put("ordinal", call.ordinal) })
            putTask(TaskRecord(taskId, sessionId, TaskKind.TOOL_CALL, replay = ReplayPolicy.AT_MOST_ONCE,
                checkpoint = intent, status = TaskStatus.RUNNING))
            putUnknownReceipt(DurableReceipt(attemptId, taskId, signature, intent))
            putDocument(pendingRef, buildJsonObject { put("taskId", taskId) })
            call
        }
        try {
            ensureActive()
            checkLease()
            val result = runner.execute(snapshot)
            ensureActive()
            check(store.lookupTask(sessionId, taskId)?.status == TaskStatus.RUNNING) { "Check is no longer running" }
            val evidence = reports.write(CheckReport(invocation, System.currentTimeMillis(), result.bounded()))
            val outcome = evidence.outcome()
            ensureActive()
            coordinator.complete(
                lease, taskId, outcome,
                listOf(
                    DurableDocumentWrite(checkRef(sessionId, taskId), Json.encodeToJsonElement(evidence).jsonObject),
                    DurableDocumentWrite(pendingRef, null),
                ),
                ReceiptMutation.Complete(attemptId, taskId, signature, outcome),
            )
            evidence
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                try {
                    if (failure is CancellationException) coordinator.cancelTree(lease, taskId)
                    else coordinator.interrupt(lease, taskId, buildJsonObject { put("error", "check_interrupted") })
                } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            }
            throw failure
        }
    } finally {
        snapshot.deleteRecursively()
    }
}

// Even a fully escaped prefix fits within the report budget. Counts are recorded separately.
private fun CheckResult.bounded(): CheckResult = if (output.length <= 128 * 1024) this
    else copy(output = output.take(128 * 1024), truncated = true)
