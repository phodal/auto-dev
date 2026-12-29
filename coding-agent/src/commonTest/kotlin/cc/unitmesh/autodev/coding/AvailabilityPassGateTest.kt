package cc.unitmesh.autodev.coding

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AvailabilityPassGateTest {
    @Test
    fun stalledFullPassCannotOverwriteNewerSnapshot() {
        val gate = AvailabilityPassGate()
        var snapshot = "stale-configured"
        val stalled = gate.beginFull()
        val recovery = gate.beginFull()
        assertTrue(gate.canCommitFull(recovery))
        snapshot = "recovered"
        gate.acceptSuccess(recovery.errorSeq)
        assertFalse(gate.canCommitFull(stalled))
        if (gate.canCommitFull(stalled)) snapshot = "stale-configured"
        assertEquals("recovered", snapshot)
        assertNull(gate.error)
    }

    @Test
    fun staleFullFailureDoesNotOverwriteNewerErrorState() {
        val gate = AvailabilityPassGate()
        val stalled = gate.beginFull()
        val recovery = gate.beginFull()
        gate.acceptSuccess(recovery.errorSeq)
        gate.acceptFailure(stalled.errorSeq, aborted = false, "stale credential list failure")
        assertNull(gate.error)
    }

    @Test
    fun staleFullSuccessCannotClearNewerError() {
        val gate = AvailabilityPassGate()
        val stalled = gate.beginFull()
        val current = gate.beginFull()
        gate.acceptFailure(current.errorSeq, aborted = false, "current credential list failure")
        assertFalse(gate.canCommitFull(stalled))
        gate.acceptSuccess(stalled.errorSeq)
        assertEquals("current credential list failure", gate.error)
    }

    @Test
    fun staleScopedFailureDoesNotOverwriteNewerFullPass() {
        val gate = AvailabilityPassGate()
        val scoped = gate.beginScoped("scoped")
        val full = gate.beginFull()
        gate.acceptSuccess(full.errorSeq)
        assertFalse(gate.canCommitScoped(scoped))
        gate.acceptScopedFailure(scoped, aborted = false, "stale provider availability failure")
        assertNull(gate.error)
    }

    @Test
    fun concurrentScopedPassesCommitIndependently() {
        val gate = AvailabilityPassGate()
        val alpha = gate.beginScoped("alpha")
        val beta = gate.beginScoped("beta")
        assertTrue(gate.canCommitScoped(alpha))
        assertTrue(gate.canCommitScoped(beta))
        gate.acceptFailure(alpha.errorSeq, aborted = false, "alpha failed")
        assertNull(gate.error)
        gate.acceptSuccess(beta.errorSeq)
        assertNull(gate.error)
    }

    @Test
    fun laterScopedPassSupersedesTheSameProvider() {
        val gate = AvailabilityPassGate()
        val first = gate.beginScoped("alpha")
        val second = gate.beginScoped("alpha")
        assertFalse(gate.canCommitScoped(first))
        assertTrue(gate.canCommitScoped(second))
        gate.acceptScopedFailure(first, aborted = false, "old alpha failure")
        assertNull(gate.error)
    }

    @Test
    fun aProviderQueryOwnsDiagnosticsButDoesNotCancelASnapshotUpdate() {
        val gate = AvailabilityPassGate()
        val full = gate.beginFull()
        val query = gate.beginQuery()
        gate.acceptFailure(query, aborted = false, "query failure")
        assertTrue(gate.canCommitFull(full))
        gate.acceptSuccess(full.errorSeq)
        assertEquals("query failure", gate.error)
        val current = gate.beginFull()
        gate.acceptSuccess(current.errorSeq)
        gate.acceptFailure(query, aborted = false, "stale failure")
        assertNull(gate.error)
    }

    @Test
    fun scopedPassInvalidatesAnInFlightFullPass() {
        val gate = AvailabilityPassGate()
        val full = gate.beginFull()
        val scoped = gate.beginScoped("alpha")
        assertFalse(gate.canCommitFull(full))
        assertTrue(gate.canCommitScoped(scoped))
        gate.acceptFailure(full.errorSeq, aborted = false, "stale full failure")
        assertNull(gate.error)
    }

    @Test
    fun cancellationDoesNotRecordAvailabilityError() {
        val gate = AvailabilityPassGate()
        val full = gate.beginFull()
        gate.acceptFailure(full.errorSeq, aborted = true, "aborted")
        assertNull(gate.error)
        val scoped = gate.beginScoped("alpha")
        gate.acceptScopedFailure(scoped, aborted = true, "aborted")
        assertNull(gate.error)
    }

    @Test
    fun currentFailureRecordsAndCurrentSuccessClears() {
        val gate = AvailabilityPassGate()
        val failed = gate.beginFull()
        gate.acceptFailure(failed.errorSeq, aborted = false, "list failed")
        assertEquals("list failed", gate.error)
        val recovered = gate.beginFull()
        assertTrue(gate.canCommitFull(recovered))
        gate.acceptSuccess(recovered.errorSeq)
        assertNull(gate.error)
    }

    @Test
    fun invalidateDropsInFlightScopedCommit() {
        val gate = AvailabilityPassGate()
        val scoped = gate.beginScoped("retired")
        gate.invalidate("retired")
        assertFalse(gate.canCommitScoped(scoped))
        gate.acceptScopedFailure(scoped, aborted = false, "late retired failure")
        assertNull(gate.error)
    }

    @Test
    fun restoreKeepsProviderGenerationsForAtomicRollback() {
        val gate = AvailabilityPassGate()
        val kept = gate.beginScoped("kept")
        val saved = gate.providerGenerations()
        gate.beginScoped("kept")
        assertFalse(gate.canCommitScoped(kept))
        gate.restoreProviderGenerations(saved)
        assertTrue(gate.canCommitScoped(kept))
    }
}
