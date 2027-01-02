package cc.unitmesh.autodev.durable.workflow

import cc.unitmesh.autodev.durable.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class DurableWorkflowTest {
    private var time = 1_000L
    private val store = MemoryDurableStore { time }
    private val input = buildJsonObject { put("ref", "input-1") }
    private val gate = Phase.Approval("approve-op-1", 100)
    private val read = Phase.Step("read", ReplayPolicy.SAFE)
    private val write = Phase.Step("write")
    private val plan = WorkflowPlan("test", 1, listOf(read, gate, write))
    private val yes = Decision("d-1", true)

    private suspend fun open(owner: String = "a"): SessionLease {
        val lease = store.acquire("s", owner, 10)
        store.bind(lease, DurableBinding("user", "s", "local", "/project"),
            buildJsonObject { put("type", "session"); put("id", "s") })
        return lease
    }

    private fun workflow(lease: SessionLease, spec: WorkflowPlan = plan, id: String = "request") =
        DurableWorkflow(store, lease, id, spec) { time }

    @Test fun duplicateDeliveryIsReadOnlyAndIncompatibleReplaysFailClosed() = runTest {
        val lease = open()
        val run = workflow(lease)
        val accepted = run.start(input)
        val revision = store.cursor("s")!!.seq
        assertEquals(accepted, workflow(lease).start(input))
        assertFails { run.start(buildJsonObject { put("ref", "different") }) }
        assertFails { workflow(lease, plan.copy(version = 2)).start(input) }
        assertFails { workflow(lease, plan.copy(phases = listOf(write))).claim() }
        assertFails { plan.copy(phases = listOf(read, read)) }
        assertEquals(revision, store.cursor("s")!!.seq)
    }

    @Test fun concurrentClaimHasOneWinnerAndEffectsAreOutsideTheTransaction() = runTest {
        val lease = open()
        workflow(lease).start(input)
        val jobs = List(20) { async { workflow(lease).claim() } }
        val work = assertIs<Dispatch.Execute>(jobs.awaitAll().filterNotNull().single())
        val run = workflow(lease)
        assertNull(run.claim())
        assertEquals(1, work.state.attempt)
        assertEquals(RunStatus.WAITING, run.complete(work, input).status)
        assertFails { run.complete(work, input) }
    }

    @Test fun invalidPersistedPrefixCannotSkipAnApprovalOrRestartAnUncertainStep() = runTest {
        val lease = open()
        val run = workflow(lease)
        run.start(input)
        run.complete(run.claim()!!, input)
        val ref = DocumentRef(DurableWorkflow.KIND, "s", "request")
        val waiting = assertNotNull(store.readDocument("s", ref))
        assertEquals(Delivery.ACCEPTED, run.decide(gate.key, yes))
        val ready = assertNotNull(store.readDocument("s", ref))
        run.claim()
        val active = assertNotNull(store.readDocument("s", ref))
        val corrupt = listOf(
            ready - "schema", ready + ("schema" to JsonPrimitive(2)),
            ready - "decisions", ready - "results", waiting - "untilMillis",
            active + ("status" to JsonPrimitive("READY")), active - "generation",
            waiting + ("status" to JsonPrimitive("COMPLETED")),
        )
        for (bad in corrupt) {
            store.commit(lease) { putDocument(ref, JsonObject(bad)) }
            val revision = store.cursor("s")!!.seq
            assertFailsWith<IllegalArgumentException> { run.claim() }
            assertEquals(revision, store.cursor("s")!!.seq)
        }
    }

    @Test fun consecutiveGatesAndAClosingDecisionSurviveReopen() = runTest {
        val finalGate = Phase.Approval("publish", 200)
        val approvals = plan.copy(phases = listOf(gate, finalGate))
        val a = workflow(open(), approvals)
        assertEquals(RunStatus.WAITING, a.start(input).status)
        assertEquals(Delivery.ACCEPTED, a.decide(gate.key, yes))
        time += 10
        val b = workflow(open("b"), approvals)
        assertEquals(1_200L, b.snapshot()!!.untilMillis)
        assertEquals(Delivery.DUPLICATE, b.decide(gate.key, yes))
        assertEquals(Delivery.ACCEPTED, b.decide(finalGate.key, Decision("second", true)))
        assertEquals(RunStatus.COMPLETED, b.snapshot()!!.status)
        assertNull(b.claim())
    }

    @Test fun cancellationWhileWaitingClosesTheGatePermanently() = runTest {
        val run = workflow(open())
        run.start(input)
        run.complete(run.claim()!!, input)
        assertNull(run.cancel().untilMillis)
        time += 200
        val next = workflow(open("b"))
        assertEquals(Delivery.CLOSED, next.decide(gate.key, yes))
        assertNull(next.claim())
        assertEquals(RunStatus.CANCELLED, next.snapshot()!!.status)
    }

    @Test fun crashBeforeDispatchCanRetryASafeStepButFencesThePreviousWriter() = runTest {
        val a = workflow(open())
        a.start(input)
        val old = assertIs<Dispatch.Execute>(a.claim())
        time += 10
        val b = workflow(open("b"))
        val current = assertIs<Dispatch.Execute>(b.claim())
        assertEquals(2, current.state.attempt)
        assertEquals(old.state.phase, current.state.phase)
        assertTrue(current.state.generation > old.state.generation)
        assertFails { a.complete(old, input) }
        assertFails { b.complete(old, input) }
        assertEquals(RunStatus.WAITING, b.complete(current, input).status)
    }

    @Test fun expiredRetryBudgetBecomesTerminal() = runTest {
        val limited = plan.copy(phases = listOf(read.copy(maxAttempts = 1)))
        val a = workflow(open(), limited)
        a.start(input)
        assertNotNull(a.claim())
        time += 10
        val b = workflow(open("b"), limited)
        assertNull(b.claim())
        assertEquals(RunStatus.FAILED, b.snapshot()!!.status)
        assertNull(b.claim())
    }

    @Test fun approvalsAreBoundToTheCurrentGateAndCannotOverwriteOneAnother() = runTest {
        val run = workflow(open())
        run.start(input)
        assertEquals(Delivery.CLOSED, run.decide(gate.key, yes))
        val state = run.complete(run.claim()!!, input)
        assertEquals(1_100L, state.untilMillis)
        assertEquals(Delivery.CLOSED, run.decide("wrong-gate", yes))
        assertEquals(Delivery.ACCEPTED, run.decide(gate.key, yes))
        val revision = store.cursor("s")!!.seq
        assertEquals(Delivery.DUPLICATE, run.decide(gate.key, yes))
        assertFails { run.decide(gate.key, yes.copy(approved = false)) }
        assertFails { run.decide(gate.key, yes.copy(id = "other")) }
        assertEquals(revision, store.cursor("s")!!.seq)
        val result = run.complete(assertIs<Dispatch.Execute>(run.claim()), input)
        assertEquals(RunStatus.COMPLETED, result.status)
        assertEquals(setOf("read", "write"), result.results.keys)
        assertEquals(Delivery.DUPLICATE, run.decide(gate.key, yes))
        assertNull(run.claim())
    }

    @Test fun approvalDeadlineIsFixedAcrossRestartAndWinsTheExactTie() = runTest {
        val a = workflow(open())
        a.start(input)
        a.complete(a.claim()!!, input)
        time += 99
        val b = workflow(open("b"))
        assertNull(b.claim())
        assertEquals(1_100L, b.snapshot()!!.untilMillis)
        time++
        assertEquals(Delivery.CLOSED, b.decide(gate.key, yes))
        assertNull(b.claim())
        assertEquals(RunStatus.TIMED_OUT, b.snapshot()!!.status)
    }

    @Test fun denialAndCancellationNeverAdvanceToTheWrite() = runTest {
        val lease = open()
        val denied = workflow(lease)
        denied.start(input)
        denied.complete(denied.claim()!!, input)
        assertEquals(Delivery.ACCEPTED, denied.decide(gate.key, Decision("no", false)))
        assertNull(denied.claim())
        assertEquals(RunStatus.DENIED, denied.cancel().status)
        val cancelled = workflow(lease, id = "other")
        cancelled.start(input)
        val late = cancelled.claim()!!
        assertEquals(RunStatus.CANCELLED, cancelled.cancel().status)
        assertFails { cancelled.complete(late, input) }
        assertEquals(Delivery.CLOSED, cancelled.decide(gate.key, yes))
        assertNull(cancelled.claim())
    }

    @Test fun unknownUnsafeEffectCanOnlyBeVerifiedEvenAfterAnotherCrash() = runTest {
        val unsafe = plan.copy(phases = listOf(write))
        val a = workflow(open(), unsafe)
        a.start(input)
        assertIs<Dispatch.Execute>(a.claim())
        time += 10
        val b = workflow(open("b"), unsafe)
        val verify = assertIs<Dispatch.Verify>(b.claim())
        assertEquals(1, verify.state.attempt)
        assertNull(b.claim())
        time += 10
        val c = workflow(open("c"), unsafe)
        val next = assertIs<Dispatch.Verify>(c.claim())
        assertFails { c.complete(verify, input) }
        assertEquals(RunStatus.UNKNOWN, c.unknown(next).status)
        assertNull(c.claim())
        assertEquals(RunStatus.UNKNOWN, c.cancel().status)
    }

    @Test fun abandoningAReadyRunDoesNotInventUncertainty() = runTest {
        val run = workflow(open(), plan.copy(phases = listOf(write)))
        run.start(input)
        assertEquals(RunStatus.CANCELLED, run.abandonUnknown().status)
    }

    @Test fun abandoningAnInFlightSafeDeliveryRecordsUnknown() = runTest {
        val run = workflow(open(), plan.copy(phases = listOf(read)))
        run.start(input)
        val late = run.claim()!!
        assertEquals(RunStatus.UNKNOWN, run.abandonUnknown().status)
        assertFails { run.complete(late, input) }
        assertNull(run.claim())
    }

    @Test fun cancellingAnInFlightWritePreservesUncertainty() = runTest {
        val run = workflow(open(), plan.copy(phases = listOf(write)))
        run.start(input)
        val late = run.claim()!!
        assertEquals(RunStatus.UNKNOWN, run.cancel().status)
        assertFails { run.complete(late, input) }
        assertNull(run.claim())
    }

    @Test fun receiptAndCompletionCommitOrRollBackTogether() = runTest {
        val lease = open()
        val run = workflow(lease, plan.copy(phases = listOf(write)))
        run.start(input)
        val work = run.claim()!!
        store.claimReceipt(lease, DurableReceipt("attempt", "call", "sig", input))
        val revision = store.cursor("s")!!.seq
        assertFails {
            run.complete(work, input) { completeReceipt("attempt", "call", "wrong", input) }
        }
        assertEquals(revision, store.cursor("s")!!.seq)
        assertEquals(work.state, run.snapshot())
        assertNull(store.lookupReceipt("s", "attempt", "call")!!.result)
        run.complete(work, input) { completeReceipt("attempt", "call", "sig", input) }
        assertEquals(revision + 1, store.cursor("s")!!.seq)
        assertEquals(input, store.lookupReceipt("s", "attempt", "call")!!.result)
        assertEquals(RunStatus.COMPLETED, run.snapshot()!!.status)
    }

    @Test fun aClaimCannotBeAppliedToAnotherRunWithIdenticalInputs() = runTest {
        val lease = open()
        val a = workflow(lease, id = "a")
        val b = workflow(lease, id = "b")
        a.start(input)
        b.start(input)
        val first = a.claim()!!
        val second = b.claim()!!
        assertEquals(first.state, second.state)
        assertFails { b.complete(first, input) }
        assertEquals(RunStatus.RUNNING, b.snapshot()!!.status)
    }
}
