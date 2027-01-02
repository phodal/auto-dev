package cc.unitmesh.autodev.storage.sqlite

import cc.unitmesh.autodev.durable.DurableBinding
import cc.unitmesh.autodev.durable.DurableReceipt
import cc.unitmesh.autodev.durable.ReplayPolicy
import cc.unitmesh.autodev.durable.SessionLease
import cc.unitmesh.autodev.durable.workflow.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class WorkflowSqliteTest {
    private var now = 1_000L
    private val input = buildJsonObject { put("file", "a") }
    private val result = buildJsonObject { put("ok", true) }
    private val intent = DurableReceipt("attempt", "op", "v1", input)
    private val writePlan = WorkflowPlan("write", 1, listOf(Phase.Step("op")))

    private fun fixture(block: suspend (Path) -> Unit) = runTest {
        val dir = Files.createTempDirectory("workflow-reopen-")
        try { block(dir.resolve("state.sqlite")) }
        finally { dir.toFile().deleteRecursively() }
    }

    private suspend fun open(
        file: Path, owner: String, plan: WorkflowPlan = writePlan,
        block: suspend (SqliteDurableStore, SessionLease, DurableWorkflow) -> Unit,
    ) {
        SqliteDurableStore.open(file) { now }.use { store ->
            val lease = store.acquire("s", owner, 10)
            store.bind(lease, DurableBinding("user", "s", "local", "/work"),
                buildJsonObject { put("type", "session"); put("id", "s") })
            block(store, lease, DurableWorkflow(store, lease, "request", plan) { now })
            // Close the connection without releasing. The next process must wait for expiry.
        }
        now += 11
    }

    @Test fun approvalAndItsAbsoluteDeadlineSurviveDiskReopen() = fixture { file ->
        val plan = WorkflowPlan("gate", 1, listOf(
            Phase.Step("read", ReplayPolicy.SAFE), Phase.Approval("approve", 100), Phase.Step("op"),
        ))
        open(file, "a", plan) { _, _, run ->
            run.start(input)
            assertEquals(1_100L, run.complete(run.claim()!!, result).untilMillis)
        }
        val decision = Decision("d", true)
        open(file, "b", plan) { _, _, run ->
            assertNull(run.claim())
            assertEquals(1_100L, run.snapshot()!!.untilMillis)
            assertEquals(Delivery.ACCEPTED, run.decide("approve", decision))
        }
        open(file, "c", plan) { _, _, run ->
            assertEquals(Delivery.DUPLICATE, run.decide("approve", decision))
            assertEquals("op", assertIs<Dispatch.Execute>(run.claim()).state.phase)
        }
    }

    @Test fun abruptCloseWithReservedWriteStaysUnknownAcrossTwoRestarts() = fixture { file ->
        open(file, "a") { store, lease, run ->
            run.start(input)
            assertIs<Dispatch.Execute>(run.claim())
            assertNull(store.claimReceipt(lease, intent))
        }
        open(file, "b") { store, _, run ->
            val checkOnly = assertIs<Dispatch.Verify>(run.claim())
            assertEquals(intent, store.lookupReceipt("s", "attempt", "op"))
            assertEquals(RunStatus.UNKNOWN, run.unknown(checkOnly).status)
        }
        open(file, "c") { _, _, run ->
            assertNull(run.claim())
            assertEquals(RunStatus.UNKNOWN, run.start(input).status)
        }
    }

    @Test fun rejectedReceiptCannotAdvanceTheWorkflowAndConfirmedResultIsReusable() = fixture { file ->
        open(file, "a") { store, lease, run ->
            run.start(input)
            val write = run.claim()!!
            store.claimReceipt(lease, intent)
            assertFails { run.complete(write, result) { completeReceipt("attempt", "op", "other", result) } }
            assertEquals(write.state, run.snapshot())
            store.commit(lease) { completeReceipt("attempt", "op", "v1", result) }
        }
        open(file, "b") { store, _, run ->
            val checkOnly = assertIs<Dispatch.Verify>(run.claim())
            val persisted = assertNotNull(store.lookupReceipt("s", "attempt", "op"))
            assertEquals(intent.copy(result = result), persisted)
            run.complete(checkOnly, assertNotNull(persisted.result))
        }
        open(file, "c") { _, _, run ->
            assertEquals(RunStatus.COMPLETED, run.start(input).status)
            assertNull(run.claim())
        }
    }
}
