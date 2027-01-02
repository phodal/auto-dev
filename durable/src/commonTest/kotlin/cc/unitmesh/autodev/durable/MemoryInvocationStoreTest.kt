package cc.unitmesh.autodev.durable

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MemoryInvocationStoreTest {
    @Test fun restartTurnsInFlightInvocationsIntoUnknown() = runTest {
        val store = MemoryInvocationStore()
        store.start(
            WorkerInvocation(
                invocationId = "inv-1",
                sessionId = "sess-1",
                agentId = "agt-1",
                callId = "call-1",
                kind = "process.run",
                state = InvocationState.RUNNING,
                inputSummary = "sleep 30",
                startedAtMillis = 1_000,
            )
        )
        store.start(
            WorkerInvocation(
                invocationId = "inv-2",
                sessionId = "sess-1",
                agentId = "agt-1",
                kind = "files.write",
                state = InvocationState.RUNNING,
                inputSummary = "note.txt",
                startedAtMillis = 1_100,
            )
        )
        store.finish("inv-2", InvocationState.COMPLETED, 1_200, outputSummary = "ok")
        assertEquals(1, store.recoverInFlight(2_000))
        val lost = store.get("inv-1")!!
        assertEquals(InvocationState.UNKNOWN, lost.state)
        assertEquals(2_000, lost.endedAtMillis)
        assertEquals(InvocationState.COMPLETED, store.get("inv-2")!!.state)
        assertEquals(listOf("inv-1", "inv-2"), store.listBySession("sess-1").map { it.invocationId })
        assertEquals(listOf("inv-1", "inv-2"), store.listByAgent("agt-1").map { it.invocationId })
        assertNull(store.get("missing"))
        store.close()
    }
}
