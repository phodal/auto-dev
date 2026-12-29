package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.coding.session.assertValidSessionId
import cc.unitmesh.autodev.durable.DocumentRef
import cc.unitmesh.autodev.durable.DurableStore
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

@Serializable
enum class VerificationStatus {
    @SerialName("not_run") NOT_RUN,
    @SerialName("passed") PASSED,
    @SerialName("failed") FAILED,
    @SerialName("inconclusive") INCONCLUSIVE,
}

@Serializable
data class OperationRef(val attemptId: String, val callId: String, val tool: String?, val resultSha256: String?)

@Serializable
data class CheckObservation(
    val taskId: String,
    val execution: String?,
    val invocation: CheckInvocation?,
    val evidence: ExecutionEvidence?,
    val reportValid: Boolean,
    val matchesCurrent: Boolean,
    val verification: VerificationStatus,
    val reason: String,
)

/** Each run is evaluated against the current tree. Acceptance requires a separate human decision. */
@Serializable
data class VerificationSummary(
    val sessionId: String,
    val artifact: ArtifactVersion?,
    val selectedTaskId: String?,
    val execution: String?,
    val verification: VerificationStatus,
    val reason: String,
    val history: List<CheckObservation>,
    val operations: List<OperationRef>,
) {
    val unknowns: List<OperationRef> = operations.filter { it.resultSha256 == null }
    val acceptance: String = "not_assessed"
}

private fun verdict(
    evidence: ExecutionEvidence?, reportValid: Boolean, current: Boolean, unknown: Boolean,
): Pair<VerificationStatus, String> {
    val counts = evidence?.counts
    val uncertain = VerificationStatus.INCONCLUSIVE
    return when {
        unknown -> uncertain to "unknown_outcome"
        evidence == null -> uncertain to "invalid_evidence"
        !reportValid -> uncertain to "invalid_report"
        !current -> uncertain to "artifact_mismatch"
        evidence.truncated -> uncertain to "truncated"
        counts == null -> uncertain to "no_test_report"
        counts.discovered == 0 -> uncertain to "zero_tests"
        counts.failed > 0 -> VerificationStatus.FAILED to "test_failure"
        evidence.exitCode != 0 -> uncertain to "runner_error"
        !counts.allPassed -> uncertain to "incomplete_tests"
        else -> VerificationStatus.PASSED to "all_tests_passed"
    }
}

/** No lease or recovery. A broken or unassigned latest observation must never reveal an older pass. */
internal suspend fun DurableStore.observeChecks(
    binding: ExecutionBinding, reports: CheckReports, current: ArtifactVersion?, requestedTask: String? = null,
): VerificationSummary {
    val session = binding.sessionId
    val stored = load(session)
    require(stored == null || stored.binding == binding.durable()) { "Session belongs to a different execution scope" }
    val receipts = listReceipts(session)
    // Export receipt identities and result digests, never prompt contents, tool arguments or raw results.
    val operations = receipts.map { receipt ->
        OperationRef(receipt.attemptId, receipt.callId, (receipt.intent["tool"] as? JsonPrimitive)?.content,
            receipt.result?.let { canonicalJson(it).toString().checkDigest() })
    }.sortedWith(compareBy(OperationRef::attemptId, OperationRef::callId))
    val history = receipts.filter {
        it.intent["tool"] == JsonPrimitive(CHECK_TOOL) || it.attemptId.startsWith("check-attempt:")
    }.map { receipt ->
        val call = checkInvocation(binding, receipt)
        val evidence = if (receipt.result == null || call == null) null else readCheckEvidence(binding, receipt)
        val status = lookupTask(session, receipt.callId)?.status
        val valid = evidence != null && reports.valid(evidence)
        val matches = current != null && call?.artifact == current
        val (verification, reason) = verdict(evidence, valid, matches, receipt.result == null)
        CheckObservation(receipt.callId, status?.name, call, evidence, valid, matches, verification, reason)
    }.sortedBy { it.invocation?.ordinal }
    val order = readDocument(session, DocumentRef("check-order", session, "latest"))
    val ordinal = if (order == null) 0L else (order["ordinal"] as? JsonPrimitive)?.longOrNull
    val complete = ordinal == history.size.toLong() && history.withIndex().all { (i, row) -> row.invocation?.ordinal == i + 1L }
    val selected = if (requestedTask == null) history.lastOrNull() else history.singleOrNull { it.taskId == requestedTask }
    val (verification, reason) = when {
        !complete || requestedTask != null && selected == null -> VerificationStatus.INCONCLUSIVE to "invalid_history"
        operations.any { it.resultSha256 == null } -> VerificationStatus.INCONCLUSIVE to "unknown_outcome"
        selected == null -> VerificationStatus.NOT_RUN to "no_check"
        current == null -> VerificationStatus.INCONCLUSIVE to "artifact_unavailable"
        else -> selected.verification to selected.reason
    }
    return VerificationSummary(session, current, selected?.taskId, selected?.execution, verification, reason, history, operations)
}

/** Local SQLite entry point shared by the CLI and embedders. The state directory is host-owned. */
class LocalChecks(private val home: Path, private val binding: ExecutionBinding) {
    private val workspace = Path.of(binding.workspace)
    private val reports = CheckReports(home.resolve("reports"))

    init {
        assertValidSessionId(binding.sessionId)
        require(binding.target == "local-jvm" && workspace == workspace.toRealPath()) { "Expected a local workspace" }
        reports.requireOutside(workspace)
    }

    suspend fun run(requestId: String, runner: CheckRunner, authorizer: Authorizer): VerificationSummary {
        val (store, session) = openSqliteSession(home, binding, createIfMissing = true)
        return store.use {
            session.use {
                val evidence = session.executeCheck(requestId, reports, authorizer, runner)
                show(evidence.invocation.taskId)
            }
        }
    }

    suspend fun show(): VerificationSummary = show(null)

    private suspend fun show(requestedTask: String?): VerificationSummary = withContext(Dispatchers.IO) {
        val current = try { GitCheckInputs.observe(workspace) }
        catch (_: IOException) { null }
        catch (_: IllegalArgumentException) { null }
        catch (_: IllegalStateException) { null }
        val db = home.resolve("autodev.sqlite")
        if (Files.notExists(db, NOFOLLOW_LINKS)) {
            check(requestedTask == null) { "Check database unavailable" }
            require(!Files.isDirectory(home.resolve(binding.sessionId), NOFOLLOW_LINKS)) { "Expected a SQLite session" }
            return@withContext VerificationSummary(binding.sessionId, current, null, null, VerificationStatus.NOT_RUN,
                "no_check", emptyList(), emptyList())
        }
        SqliteDurableStore.openReadOnly(db).use { store ->
            // A shared DB can exist solely for other sessions. Never shadow a file-only session.
            if (Files.isDirectory(home.resolve(binding.sessionId), NOFOLLOW_LINKS)) {
                require(store.load(binding.sessionId) != null) { "Expected a SQLite session" }
            }
            store.observeChecks(binding, reports, current, requestedTask)
        }
    }
}
