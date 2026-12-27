package cc.unitmesh.autodev.coding

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RegistrationLeasesTest {
    private val leases = RegistrationLeases<String, String> { left, right -> left == right }

    @Test
    fun restoresHostWhenTheOnlyGenerationReleases() {
        val generation = Any()
        leases.install("p:local", generation, "ext", "host")
        val outcome = leases.release(generation, { "ext" }).single().second
        assertTrue(outcome.restore)
        assertEquals("host", outcome.payload)
    }

    @Test
    fun coveredReleaseKeepsTheLaterGeneration() {
        val first = Any()
        val second = Any()
        leases.install("p:local", first, "a", "host")
        leases.install("p:local", second, "b", "a")
        val covered = leases.release(first, { "b" }).single().second
        assertFalse(covered.restore)
        val owned = leases.release(second, { "b" }).single().second
        assertTrue(owned.restore)
        assertEquals("host", owned.payload)
    }

    @Test
    fun foreignOverwriteIsNotUndone() {
        val generation = Any()
        leases.install("p:local", generation, "ext", "host")
        val outcome = leases.release(generation, { "host-later" }).single().second
        assertFalse(outcome.restore)
        assertNull(outcome.payload)
    }

    @Test
    fun releasingAnUncoveredNewKeyUnregisters() {
        val generation = Any()
        leases.install("v:router/auto", generation, "route", null)
        val outcome = leases.release(generation, { "route" }).single().second
        assertTrue(outcome.restore)
        assertNull(outcome.payload)
    }

    @Test
    fun repeatedInstallsFromOneGenerationRestoreTheHost() {
        val generation = Any()
        leases.install("p:local", generation, "first", "host")
        leases.install("p:local", generation, "second", "first")
        val outcome = leases.release(generation, { "second" }).single().second
        assertTrue(outcome.restore)
        assertEquals("host", outcome.payload)
    }
    @Test
    fun hostChangeBetweenTwoInstallsSupersedesOlderExtensions() {
        val first = Any()
        val second = Any()
        leases.install("key", first, "a", "initial")
        leases.install("key", second, "b", "new-host")
        assertFalse(leases.holds("key", first))
        val outcome = leases.releaseKey("key", second, "b")
        assertEquals("new-host", outcome.payload)
        assertTrue(outcome.restore)
        assertTrue(leases.release(first) { "new-host" }.isEmpty())
    }

    @Test
    fun replacingAnEarlierGenerationPreservesAnInterleavedOwner() {
        val a = Any()
        val b = Any()
        leases.install("key", a, "a", "host")
        leases.install("key", b, "b", "a")
        leases.install("key", a, "a2", "b")
        assertEquals("b", leases.releaseKey("key", a, "a2").payload)
        assertEquals("host", leases.releaseKey("key", b, "b").payload)
    }
}
