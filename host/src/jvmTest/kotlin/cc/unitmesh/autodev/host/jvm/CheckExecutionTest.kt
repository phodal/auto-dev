package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.durable.DocumentRef
import cc.unitmesh.autodev.durable.DurableDocumentWrite
import cc.unitmesh.autodev.durable.DurableReceipt
import cc.unitmesh.autodev.durable.ReceiptMutation
import cc.unitmesh.autodev.durable.ReplayPolicy
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import cc.unitmesh.autodev.durable.StoreTaskRunner
import cc.unitmesh.autodev.durable.TaskKind
import cc.unitmesh.autodev.durable.TaskRecord
import cc.unitmesh.autodev.durable.TaskStatus
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.Permission
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.io.path.deleteRecursively
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Integration tests for [executeCheck] against a real Git repository, a real SQLite file that is
 * closed and reopened, and real child processes. The runner is a test double; it never calls a model.
 */
class CheckExecutionTest {
    private val scratch = Files.createTempDirectory("autodev-check-test-").toRealPath()
    private val db = scratch.resolve("store.db")
    private val reportDir = scratch.resolve("reports")
    private val reports = CheckReports(reportDir)

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest fun cleanup() = scratch.deleteRecursively()

    private fun repo(): Path {
        val root = Files.createTempDirectory(scratch, "repo-")
        git(root, "init")
        Files.writeString(root.resolve("a.txt"), "original\n")
        git(root, "add", "a.txt")
        git(
            root,
            "-c", "user.email=test@example.com",
            "-c", "user.name=Test",
            "-c", "commit.gpgsign=false",
            "commit", "-m", "init",
        )
        return root
    }

    private fun git(dir: Path, vararg args: String): String {
        val process = ProcessBuilder("git", *args).directory(dir.toFile()).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $output" }
        return output
    }

    /** Real child process `git hash-object a.txt` executed inside the snapshot directory. */
    private fun hashObject(snapshot: Path): CheckResult {
        val process = ProcessBuilder("git", "hash-object", "a.txt")
            .directory(snapshot.toFile())
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8).trim()
        val exit = process.waitFor()
        return CheckResult(exit, null, output, truncated = false)
    }

    private class TestRunner(
        override val name: String = "git-hash-object",
        override val command: List<String> = listOf("git", "hash-object", "a.txt"),
        val runs: AtomicInteger = AtomicInteger(),
        private val body: suspend (Path) -> CheckResult,
    ) : CheckRunner {
        override suspend fun execute(snapshot: Path): CheckResult {
            runs.incrementAndGet()
            return body(snapshot)
        }
    }

    private fun taskId(requestId: String) = "check:${requestId.checkDigest()}"

    private fun attemptId(requestId: String) = "check-attempt:${requestId.checkDigest()}"

    private fun binding(repo: Path, sessionId: String = "session") =
        ExecutionBinding("me", sessionId, "local-jvm", repo.toString())

    /** Allows a PROCESS check only when the tool and exact command match the runner. */
    private fun authorizer(runner: CheckRunner) = Authorizer { operation ->
        val command = (operation.arguments["command"] as? JsonArray)
            ?.map { (it as JsonPrimitive).content }
        if (operation.effect == Effect.PROCESS &&
            operation.toolName == "autodev.check" &&
            command == runner.command
        ) Permission.Allow else Permission.Deny("unexpected check operation")
    }

    @Test
    fun successRecordsEvidenceAndOrdinalAndSurvivesReopen() = runBlocking {
        val repo = repo()
        val expected = hashObject(repo)
        val runner = TestRunner { snapshot ->
            // Mutate the original while the runner is active. The subprocess must still read the original bytes.
            Files.writeString(repo.resolve("a.txt"), "changed after copy\n")
            hashObject(snapshot)
        }
        val binding = binding(repo)
        val first = SqliteDurableStore.open(db).use { store ->
            DurableSession.open(store, binding, owner = "writer").use { session ->
                val evidence = session.executeCheck("req-1", reports, authorizer(runner), runner)
                assertEquals(repo.toString(), evidence.invocation.workspace)
                assertEquals(1L, evidence.invocation.ordinal)
                assertEquals("sqlite", evidence.invocation.backend)
                assertEquals(0, evidence.exitCode)
                val report = Json.decodeFromString<CheckReport>(Files.readString(reportDir.resolve(evidence.report.file)))
                assertEquals(expected.output, report.result.output)
                val task = assertNotNull(store.lookupTask("session", evidence.invocation.taskId))
                val receipt = store.listReceipts("session").single()
                assertEquals(TaskStatus.COMPLETED, task.status)
                assertEquals(receipt.result, task.checkpoint)
                assertEquals(Json.encodeToJsonElement(evidence.invocation), receipt.intent["check"])
                evidence
            }
        }
        SqliteDurableStore.open(db).use { store ->
            DurableSession.open(store, binding, owner = "next").use { session ->
                val receipt = store.listReceipts("session").single()
                val ref = checkRef("session", receipt.callId)
                assertEquals(JsonPrimitive(ref.id), receipt.result?.get("evidence"))
                val stored = assertNotNull(store.readDocument("session", ref))
                assertEquals(first, Json.decodeFromJsonElement<ExecutionEvidence>(stored))
                assertEquals(first, store.readCheckEvidence(binding, receipt))
                assertTrue(reports.valid(first))
                val second = session.executeCheck("req-2", reports, authorizer(runner), runner)
                assertEquals(2L, second.invocation.ordinal)
                assertNotEquals(first.invocation.artifact.sha256, second.invocation.artifact.sha256)
                assertEquals(first, session.executeCheck("req-1", reports, authorizer(runner), runner))
                assertEquals(2, runner.runs.get())
                assertEquals(stored, store.readDocument("session", ref))
                val foreign = first.copy(invocation = first.invocation.copy(sessionId = "other"))
                store.commit(session.lease) { putDocument(ref, Json.encodeToJsonElement(foreign).jsonObject) }
                assertNull(store.readCheckEvidence(binding, receipt))
                assertFails { session.executeCheck("req-1", reports, authorizer(runner), runner) }
                assertEquals(2, runner.runs.get())
            }
            DurableSession.open(store, this@CheckExecutionTest.binding(repo, "other"), owner = "writer").use { other ->
                val isolated = other.executeCheck("req-1", reports, authorizer(runner), runner)
                assertEquals("other", isolated.invocation.sessionId)
                assertEquals(1L, isolated.invocation.ordinal)
                assertNotEquals(first.report.file, isolated.report.file)
                assertTrue(reports.valid(isolated))
                assertNull(store.readDocument("other", checkRef("session", isolated.invocation.taskId)))
            }
        }
        Unit
    }

    @Test
    fun failingRunnerLeavesUnknownReceiptAndRecoveryRefusesRetry() = runBlocking {
        val repo = repo()
        val failing = TestRunner { _ -> throw IllegalStateException("boom") }

        SqliteDurableStore.open(db).use { store ->
            DurableSession.open(store, binding(repo), owner = "writer").use { session ->
                assertFails {
                    session.executeCheck("req-fail", reports, authorizer(failing), failing)
                }
            }
        }

        // Reopen: the durable task is INTERRUPTED with a null receipt result.
        SqliteDurableStore.open(db).use { store ->
            DurableSession.open(store, binding(repo), owner = "writer").use { session ->
                val task = assertNotNull(store.lookupTask("session", taskId("req-fail")))
                assertEquals(TaskStatus.INTERRUPTED, task.status)
                val receipt = assertNotNull(
                    store.lookupReceipt("session", attemptId("req-fail"), taskId("req-fail"))
                )
                assertNull(receipt.result)

                StoreTaskRunner(store).resumeUnfinished(session.lease)
                assertFails { session.executeCheck("different-id", reports, authorizer(failing), failing) }
                assertFails {
                    session.executeCheck("req-fail", reports, authorizer(failing), failing)
                }
            }
        }
        assertEquals(1, failing.runs.get())
    }


    @Test
    fun lateCompletionAfterCancellationLeavesCancelledAndNoEvidence() = runBlocking {
        val repo = repo()

        SqliteDurableStore.open(db).use { store ->
            DurableSession.open(store, binding(repo), owner = "writer").use { session ->
                val runner = TestRunner { _ ->
                    val receipt = store.listReceipts("session").single()
                    StoreTaskRunner(store).cancelTree(session.lease, receipt.callId)
                    CheckResult(0, null, "late", truncated = false)
                }
                assertFails {
                    session.executeCheck("req-cancel", reports, authorizer(runner), runner)
                }
                val task = assertNotNull(store.lookupTask("session", taskId("req-cancel")))
                assertEquals(TaskStatus.CANCELLED, task.status)
                assertNull(store.readDocument("session", DocumentRef("execution-evidence", "session", taskId("req-cancel"))))
                val receipt = assertNotNull(store.lookupReceipt("session", attemptId("req-cancel"), taskId("req-cancel")))
                assertNull(receipt.result)
                assertEquals(1, runner.runs.get())
            }
        }
    }


    @Test
    fun deniedAuthorizationCreatesNoReceiptAndRunsNothing() = runBlocking {
        val repo = repo()
        val runner = TestRunner { _ -> error("must not run") }

        SqliteDurableStore.open(db).use { store ->
            DurableSession.open(store, binding(repo), owner = "writer").use { session ->
                val deny = Authorizer { Permission.Deny("not allowed") }
                assertFails {
                    session.executeCheck("req-deny", reports, deny, runner)
                }
                assertEquals(0, runner.runs.get())
                assertNull(store.lookupTask("session", taskId("req-deny")))
                assertEquals(emptyList(), store.listReceipts("session"))
            }
        }
    }


    @Test
    fun mismatchedSignatureRollsBackTaskReceiptAndDocument() = runBlocking {
        val repo = repo()

        SqliteDurableStore.open(db).use { store ->
            DurableSession.open(store, binding(repo), owner = "writer").use { session ->
                val args = buildJsonObject { put("cmd", "run") }
                val id = "rollback-task"
                val ref = DocumentRef("execution-evidence", "session", id)
                val evidence = buildJsonObject { put("exit", 0) }
                store.commit(session.lease) {
                    putTask(
                        TaskRecord(
                            id, "session", TaskKind.TOOL_CALL,
                            replay = ReplayPolicy.AT_MOST_ONCE,
                            checkpoint = args, status = TaskStatus.RUNNING,
                        )
                    )
                    putUnknownReceipt(DurableReceipt("attempt-1", id, "sig-1", args))
                }

                assertFails {
                    StoreTaskRunner(store).complete(
                        session.lease, id, evidence,
                        documents = listOf(DurableDocumentWrite(ref, evidence)),
                        receipt = ReceiptMutation.Complete("attempt-1", id, "wrong-signature", evidence),
                    )
                }

                assertEquals(TaskStatus.RUNNING, store.lookupTask("session", id)!!.status)
                assertNull(store.readDocument("session", ref))
                val receipt = assertNotNull(store.lookupReceipt("session", "attempt-1", id))
                assertNull(receipt.result)
                assertEquals("sig-1", receipt.signature)
            }
        }
    }

    @Test fun verificationRequiresCompleteCountsAndNoUnknownEffects() = runBlocking {
        val binding = binding(repo())
        val artifact = GitCheckInputs.observe(Path.of(binding.workspace))
        val passing = CheckResult(0, CheckCounts(1, 1, 1, 0, 0), "test", false)
        SqliteDurableStore.open(db).use { store ->
            DurableSession.open(store, binding, owner = "writer").use { session ->
                suspend fun observe() = store.observeChecks(binding, reports, artifact)
                for ((index, result) in listOf(
                    passing.copy(truncated = true), passing.copy(counts = CheckCounts(1, 0, 0, 0, 1)),
                    passing.copy(counts = null), passing.copy(exitCode = 1), passing,
                ).withIndex()) {
                    val runner = TestRunner { result }
                    session.executeCheck("req-$index", reports, authorizer(runner), runner)
                    val summary = observe()
                    assertEquals(TaskStatus.COMPLETED.name, summary.execution)
                    assertEquals(listOf("truncated", "incomplete_tests", "no_test_report", "runner_error",
                        "all_tests_passed")[index], summary.reason)
                    assertEquals(if (index == 4) VerificationStatus.PASSED else VerificationStatus.INCONCLUSIVE,
                        summary.verification)
                }
                store.commit(session.lease) {
                    putUnknownReceipt(DurableReceipt("other", "write", "signature", buildJsonObject { put("tool", "write") }))
                }
                val summary = observe()
                assertEquals(5, summary.history.size)
                assertEquals(VerificationStatus.INCONCLUSIVE, summary.verification)
                assertEquals("write", summary.unknowns.single().tool)
                assertEquals("unknown_outcome", summary.reason)
            }
        }
    }

    @Test fun invalidLatestEvidenceDoesNotExposeAnEarlierPass() = runBlocking {
        val binding = binding(repo())
        val runner = TestRunner { CheckResult(0, CheckCounts(1, 1, 1, 0, 0), "test", false) }
        SqliteDurableStore.open(db).use { store ->
            DurableSession.open(store, binding, owner = "writer").use { session ->
                val first = session.executeCheck("first", reports, authorizer(runner), runner)
                val last = session.executeCheck("last", reports, authorizer(runner), runner)
                val ref = checkRef(binding.sessionId, last.invocation.taskId)
                store.commit(session.lease) { putDocument(ref, Json.encodeToJsonElement(first).jsonObject) }
                suspend fun observe() = store.observeChecks(binding, reports, first.invocation.artifact)
                assertEquals("invalid_evidence", observe().reason)
                store.commit(session.lease) {
                    putDocument(DocumentRef("check-order", binding.sessionId, "latest"), buildJsonObject { put("ordinal", 1) })
                }
                assertEquals("invalid_history", observe().reason)
                assertEquals(VerificationStatus.INCONCLUSIVE, observe().verification)
            }
        }
    }

    @Test fun malformedExtraReceiptCannotExposeAnEarlierPass() = runBlocking {
        val binding = binding(repo())
        val runner = TestRunner { CheckResult(0, CheckCounts(1, 1, 1, 0, 0), "test", false) }
        SqliteDurableStore.open(db).use { store ->
            DurableSession.open(store, binding, owner = "writer").use { session ->
                val good = session.executeCheck("good", reports, authorizer(runner), runner)
                store.commit(session.lease) {
                    putUnknownReceipt(DurableReceipt("other", "broken", "bad", buildJsonObject { put("tool", CHECK_TOOL) }))
                }
                val summary = store.observeChecks(binding, reports, good.invocation.artifact)
                assertEquals("invalid_history", summary.reason)
                assertEquals(VerificationStatus.INCONCLUSIVE, summary.verification)
                assertEquals(2, summary.history.size)
                assertEquals(good, summary.history.single { it.taskId == good.invocation.taskId }.evidence)
                assertNull(summary.history.single { it.taskId == "broken" }.invocation)
            }
        }
    }

    @Test fun cancellingTheCheckCoroutinePreservesTheReservation() = runBlocking {
        val binding = binding(repo())
        val entered = CompletableDeferred<Unit>()
        val runner = TestRunner { entered.complete(Unit); awaitCancellation() }
        SqliteDurableStore.open(db).use { store ->
            DurableSession.open(store, binding, owner = "writer").use { session ->
                val job = launch { session.executeCheck("cancel", reports, authorizer(runner), runner) }
                withTimeout(10_000) { entered.await(); job.cancelAndJoin() }
                val summary = store.observeChecks(binding, reports, null)
                assertEquals("CANCELLED", summary.execution)
                assertEquals(taskId("cancel"), summary.unknowns.single().callId)
                assertNull(summary.history.single().evidence)
                assertFails { session.executeCheck("another", reports, authorizer(runner), runner) }
                assertEquals(1, runner.runs.get())
            }
        }
    }
}
