package cc.unitmesh.autodev.coding.resources

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PackageVersionsTest {
    @Test
    fun compareMatchesPiVersionCheckAndSemverOrder() {
        assertTrue(comparePackageVersions("0.70.6", "0.70.5")!! > 0)
        assertEquals(0, comparePackageVersions("0.70.5", "0.70.5"))
        assertTrue(comparePackageVersions("0.70.4", "0.70.5")!! < 0)
        assertTrue(comparePackageVersions("5.0.0-beta.20", "5.0.0-beta.9")!! > 0)
        assertTrue(comparePackageVersions("1.2.3", "1.0.0")!! > 0)
        assertTrue(comparePackageVersions("1.9.0", "2.0.0")!! < 0)
        assertEquals(0, comparePackageVersions("1.2.3+build", "1.2.3+other"))
        assertEquals(0, comparePackageVersions("v1.2.3", "1.2.3"))
        assertTrue(comparePackageVersions("1.0.0-alpha", "1.0.0")!! < 0)
        assertTrue(comparePackageVersions("1.0.0-alpha.1", "1.0.0-alpha")!! > 0)
        assertTrue(comparePackageVersions("1.0.0-1", "1.0.0-alpha")!! < 0)
        assertNull(comparePackageVersions("1.2", "1.2.3"))
        assertNull(comparePackageVersions("latest", "1.0.0"))
        assertNull(comparePackageVersions("01.2.3", "1.2.3"))
        assertEquals(0, comparePackageVersions("1.0.0-9007199254740992", "1.0.0-9007199254740992"))
        assertTrue(comparePackageVersions("1.0.0-9007199254740992", "1.0.0-9007199254740991")!! > 0)
        assertTrue(comparePackageVersions("1.0.0-9007199254740992", "1.0.0-alpha")!! < 0)
        assertTrue(comparePackageVersions("1.0.0-2", "1.0.0-9007199254740992")!! < 0)
        assertNull(comparePackageVersions("1.0.0-01", "1.0.0-1"))
        assertNull(comparePackageVersions("1.0.0-9007199254740992", "1.0.0-01"))
    }

    @Test
    fun canonicalVersionMatchesNpmValid() {
        assertEquals("1.2.3", canonicalPackageVersion("1.2.3"))
        assertEquals("1.2.3", canonicalPackageVersion("v1.2.3"))
        assertEquals("1.2.3", canonicalPackageVersion("1.2.3+sha"))
        assertEquals("1.2.3-beta", canonicalPackageVersion("1.2.3-beta+sha"))
        assertEquals("1.2.3", canonicalPackageVersion(" 1.2.3 "))
        assertNull(canonicalPackageVersion("01.2.3"))
        assertNull(canonicalPackageVersion("V1.2.3"))
        assertNull(canonicalPackageVersion("^1.2.3"))
        assertNull(canonicalPackageVersion("1.2"))
        assertNull(canonicalPackageVersion("latest"))
        assertEquals("1.0.0-9007199254740992", canonicalPackageVersion("1.0.0-9007199254740992"))
        assertNull(canonicalPackageVersion("1.0.0-01"))
    }

    @Test
    fun canonicalRangeMatchesNpmValidRange() {
        assertEquals("1.2.3", canonicalPackageRange("1.2.3"))
        assertEquals("1.2.3", canonicalPackageRange("=1.2.3"))
        assertEquals("1.2.3", canonicalPackageRange("v1.2.3"))
        assertEquals("1.2.3", canonicalPackageRange("1.2.3+sha"))
        assertEquals(">=1.2.3 <2.0.0-0", canonicalPackageRange("^1.2.3"))
        assertEquals(">=1.0.0 <2.0.0-0", canonicalPackageRange("^1.0.0"))
        assertEquals(">=0.2.3 <0.3.0-0", canonicalPackageRange("^0.2.3"))
        assertEquals(">=0.0.3 <0.0.4-0", canonicalPackageRange("^0.0.3"))
        assertEquals(">=1.2.3 <1.3.0-0", canonicalPackageRange("~1.2.3"))
        assertEquals(">=1.2.0 <1.3.0-0", canonicalPackageRange("~1.2"))
        assertEquals(">=1.0.0 <2.0.0-0", canonicalPackageRange("1.x"))
        assertEquals(">=1.2.0 <1.3.0-0", canonicalPackageRange("1.2"))
        assertEquals(">=1.2.3 <=2.3.4", canonicalPackageRange("1.2.3 - 2.3.4"))
        assertEquals(">=1.0.0 <2.0.0-0||>=2.0.0 <3.0.0-0", canonicalPackageRange("^1.0.0 || ^2.0.0"))
        assertEquals("*", canonicalPackageRange("*"))
        assertEquals("*", canonicalPackageRange(""))
        assertEquals("*", canonicalPackageRange(">=0.0.0"))
        assertEquals("<0.0.1-0", canonicalPackageRange("^0.0.0"))
        assertEquals("<1.0.0-0", canonicalPackageRange("^0"))
        assertEquals(">1.2.3", canonicalPackageRange(">1.2.3"))
        assertEquals(">=1.2.3 <2.0.0", canonicalPackageRange(">=1.2.3 <2.0.0"))
        assertNull(canonicalPackageRange("latest"))
        assertNull(canonicalPackageRange("1.2.3.4"))
        assertNull(canonicalPackageRange("01.2.3"))
        assertNull(canonicalPackageRange("^1.2.3.4"))
        assertNull(canonicalPackageRange("v"))
        assertEquals("<0.0.0-0", canonicalPackageRange(">*"))
        assertEquals(">=1.2.0", canonicalPackageRange(">=1.2.x"))
        assertEquals(">=1.3.0", canonicalPackageRange(">1.2.x"))
        assertEquals("<1.3.0-0", canonicalPackageRange("<=1.2.x"))
        assertEquals("<2.0.0-0", canonicalPackageRange("<=1.x"))
        assertEquals("<1.0.0-0", canonicalPackageRange("<1.x"))
        assertEquals("<1.2.0-0", canonicalPackageRange("<1.2.x"))
        assertEquals(">=1.2.3-beta <2.0.0-0", canonicalPackageRange("^1.2.3-beta"))
        assertEquals("1.0.0-9007199254740992", canonicalPackageRange("1.0.0-9007199254740992"))
    }

    @Test
    fun satisfiesFiltersInstalledCacheLikePackageManager() {
        assertTrue(satisfiesPackageVersion("1.0.0", "1.0.0"))
        assertFalse(satisfiesPackageVersion("1.0.1", "1.0.0"))
        assertTrue(satisfiesPackageVersion("1.0.0", "^1.0.0"))
        assertTrue(satisfiesPackageVersion("1.2.0", "^1.0.0"))
        assertFalse(satisfiesPackageVersion("2.0.0", "^1.0.0"))
        assertTrue(satisfiesPackageVersion("1.3.1", "^1.0.0"))
        assertFalse(satisfiesPackageVersion("1.0.0", "2.0.0"))
        assertTrue(satisfiesPackageVersion("1.2.3", "~1.2.3"))
        assertFalse(satisfiesPackageVersion("1.3.0", "~1.2.3"))
        assertTrue(satisfiesPackageVersion("1.2.4", "1.2.3 - 2.3.4"))
        assertTrue(satisfiesPackageVersion("2.3.4", "1.2.3 - 2.3.4"))
        assertFalse(satisfiesPackageVersion("2.3.5", "1.2.3 - 2.3.4"))
        assertTrue(satisfiesPackageVersion("2.1.0", "^1.0.0 || ^2.0.0"))
        assertTrue(satisfiesPackageVersion("1.2.3", "*"))
        assertFalse(satisfiesPackageVersion("1.2.3-alpha", "*"))
        assertFalse(satisfiesPackageVersion("1.2.3-alpha", "^1.2.3"))
        assertTrue(satisfiesPackageVersion("1.2.3-beta.1", "^1.2.3-beta"))
        assertFalse(satisfiesPackageVersion("1.2.4-beta", "^1.2.3-beta"))
        assertTrue(satisfiesPackageVersion("v1.2.3", "^1.0.0"))
        assertFalse(satisfiesPackageVersion("1.2.3", "latest"))
        assertFalse(satisfiesPackageVersion("not-a-version", "^1.0.0"))
        assertTrue(satisfiesPackageVersion("1.2.3", ">=1.2.3 <2.0.0-0"))
        assertFalse(satisfiesPackageVersion("2.0.0-alpha", "<=1.x >=2.0.0-alpha"))
        assertFalse(satisfiesPackageVersion("2.0.0-0", "<=1.x >=2.0.0-alpha"))
        assertTrue(satisfiesPackageVersion("1.9.9", "<=1.x"))
        assertFalse(satisfiesPackageVersion("2.0.0-alpha", "<=1.x"))
        assertTrue(satisfiesPackageVersion("1.2.3-beta", "^1.2.3-beta"))
        assertTrue(satisfiesPackageVersion("1.2.3-beta.0", "^1.2.3-beta"))
        assertFalse(satisfiesPackageVersion("1.2.3-alpha", "^1.2.3-beta"))
        assertTrue(satisfiesPackageVersion("1.2.3", "^1.2.3-beta"))
        assertTrue(satisfiesPackageVersion("1.2.4", "^1.2.3-beta"))
        assertFalse(satisfiesPackageVersion("1.2.2", "^1.2.3-beta"))
        assertFalse(satisfiesPackageVersion("2.0.0-0", "^1.2.3-beta"))
        assertFalse(satisfiesPackageVersion("2.0.0", "^1.2.3-beta"))
        assertFalse(satisfiesPackageVersion("1.2.3-beta", "^1.2.3"))
        assertTrue(satisfiesPackageVersion("1.0.0-9007199254740992", "1.0.0-9007199254740992"))
        assertFalse(satisfiesPackageVersion("1.0.0-9007199254740992", "^1.0.0"))
    }

    @Test
    fun docsExamplesDistinguishPinnedExactVersionsFromRanges() {
        assertEquals("1.2.3", canonicalPackageRange("1.2.3"))
        assertTrue(comparePackageVersions("1.2.3", "1.2.3") == 0)
        assertEquals(">=1.2.3 <2.0.0-0", canonicalPackageRange("^1.2.3"))
        assertNull(canonicalPackageRange("latest"))
        assertTrue(satisfiesPackageVersion("1.2.3", "1.2.3"))
        assertFalse(satisfiesPackageVersion("1.2.4", "1.2.3"))
    }

    @Test
    fun updateCheckUsesCompareAndRangeMaxima() {
        val viewed = listOf("1.0.0", "1.2.0")
        val latest = viewed.filter { canonicalPackageRange("^1.0.0") != null && satisfiesPackageVersion(it, "^1.0.0") }
            .maxWithOrNull { left, right -> comparePackageVersions(left, right) ?: 0 }
        assertEquals("1.2.0", latest)
        assertTrue(comparePackageVersions(latest!!, "1.0.0")!! > 0)

        val current = listOf("1.0.0", "1.3.1", "1.0.2")
            .filter { satisfiesPackageVersion(it, "^1.0.0") }
            .maxWithOrNull { left, right -> comparePackageVersions(left, right) ?: 0 }
        assertEquals("1.3.1", current)
        assertFalse(comparePackageVersions(current!!, "1.3.1")!! > 0)

        assertFalse(comparePackageVersions("1.9.0", "2.0.0")!! > 0)
        assertTrue(comparePackageVersions("1.2.3", "1.0.0")!! > 0)
    }

    @Test
    fun oversizedAndUnsafeInputsAreRejected() {
        val tooLong = "1".repeat(257)
        assertNull(canonicalPackageRange(tooLong))
        assertNull(canonicalPackageRange("^$tooLong"))
        assertFalse(satisfiesPackageVersion("1.0.0", tooLong))
        assertFalse(satisfiesPackageVersion(tooLong, "^1.0.0"))
        assertNull(comparePackageVersions(tooLong, "1.0.0"))
        assertNull(comparePackageVersions("1.0.0", "9".repeat(5000)))
        assertNull(canonicalPackageRange("9007199254740992.0.0"))
        assertNull(comparePackageVersions("9007199254740992.0.0", "1.0.0"))
        assertNull(canonicalPackageRange("1.0.0-01"))
        assertEquals(0, comparePackageVersions("1.0.0-99999999999999999999", "1.0.0-99999999999999999999"))
        assertFalse(satisfiesPackageVersion("1.0.0", "1.0.0 || ".repeat(40) + "1.0.0"))
        assertNull(canonicalPackageRange(("^1.0.0 || ").repeat(40) + "^1.0.0"))
    }
}
