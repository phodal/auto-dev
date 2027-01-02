package cc.unitmesh.autodev.worker

import cc.unitmesh.autodev.durable.DurableBinding
import cc.unitmesh.autodev.durable.ReplayPolicy
import cc.unitmesh.autodev.durable.workflow.Dispatch
import cc.unitmesh.autodev.durable.workflow.DurableWorkflow
import cc.unitmesh.autodev.durable.workflow.Phase
import cc.unitmesh.autodev.durable.workflow.RunStatus
import cc.unitmesh.autodev.durable.workflow.WorkflowPlan
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs

class WorkerFencingTest {
    @Test fun lateWorkerWritebackIsRejectedAfterTakeover() = runTest {
        val dir = Files.createTempDirectory("worker-fence")
        val file = dir.resolve("sessions.sqlite")
        var now = 1_000L
        val plan = WorkflowPlan("deliver", 1, listOf(Phase.Step("deliver", ReplayPolicy.AT_MOST_ONCE, 3)))
        val input = buildJsonObject { put("requestId", "r1") }
        SqliteDurableStore.open(file) { now }.use { store ->
            val first = store.acquire("s", "worker-a", 10)
            store.bind(first, DurableBinding("owner", "s", "machine", "/work"), buildJsonObject { put("type", "session"); put("id", "s") })
            val run = DurableWorkflow(store, first, "r1", plan) { now }
            run.start(input)
            val claimed = assertIs<Dispatch.Execute>(run.claim())
            now += 11
            SqliteDurableStore.open(file) { now }.use { next ->
                val second = next.acquire("s", "worker-b", 10)
                val takeover = DurableWorkflow(next, second, "r1", plan) { now }
                val verify = assertIs<Dispatch.Verify>(takeover.claim())
                assertFails { run.complete(claimed, input) }
                assertEquals(RunStatus.UNKNOWN, takeover.unknown(verify).status)
                assertFails { run.complete(claimed, buildJsonObject { put("late", true) }) }
            }
        }
        dir.toFile().deleteRecursively()
    }

    @Test fun daemonHeartbeatIsHealthEvidenceOnly() {
        assertTrue(RemoteExecutionEnv("worker", "http://127.0.0.1:9").capabilities.liveRecovery == "none")
        assertFalse(RemoteExecutionEnv("worker", "http://127.0.0.1:9").capabilities.credentialEgress)
    }
}

private fun assertTrue(value: Boolean) = kotlin.test.assertTrue(value)
private fun assertFalse(value: Boolean) = kotlin.test.assertFalse(value)
