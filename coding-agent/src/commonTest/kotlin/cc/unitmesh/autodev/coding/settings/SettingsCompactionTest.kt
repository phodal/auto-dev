package cc.unitmesh.autodev.coding.settings

import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsCompactionTest {
    @Test
    fun invalidBaseIsReportedBeforeAValidModelOverride() {
        val storage = InMemorySettingsStorage()
        for ((raw, text) in listOf(
            "\"123\"" to "123",
            """{"limit":4}""" to "[object Object]",
            "[]" to "",
            """["x",null,[2,true],{}]""" to "x,,2,true,[object Object]",
            "null" to "null",
            "-1e-6" to "-0.000001",
            "1e-7" to "1e-7",
            "1e21" to "1e+21",
            "9007199254740992" to "9007199254740992",
        )) {
            storage.withLock(SettingsScope.GLOBAL) {
                """{"compaction":{"reserveTokens":$raw,"modelOverrides":{"p/m":{"reserveTokens":0}}}}"""
            }
            val error = assertFailsWith<IllegalArgumentException> {
                SettingsManager(storage).getCompactionSettings("p", "m")
            }
            assertEquals(
                "Invalid compaction.reserveTokens setting: $text. Expected a non-negative safe integer.",
                error.message,
            )
        }
    }

    @Test
    fun nonFiniteOverridesAreValidatedOnlyForTheRequestedFieldAndModel() {
        val manager = SettingsManager()
        for (number in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            manager.applyOverrides(buildJsonObject {
                putJsonObject("compaction") {
                    putJsonObject("modelOverrides") {
                        putJsonObject("p/a/b") { put("keepRecentTokens", number) }
                    }
                }
            })
            assertEquals(manager.getCompactionSettings(), manager.getCompactionSettings("p", "other"))
            assertEquals(JsonPrimitive(16384), manager.getCompactionTokenSetting("reserveTokens", "p", "a/b"))
            val error = assertFailsWith<IllegalArgumentException> { manager.getCompactionSettings("p", "a/b") }
            assertEquals(
                "Invalid compaction.modelOverrides[\"p/a/b\"].keepRecentTokens setting: $number. " +
                    "Expected a non-negative safe integer.",
                error.message,
            )
        }
        manager.reload()
        assertEquals(manager.getCompactionSettings(), manager.getCompactionSettings("p", "a/b"))
    }

    @Test
    fun replacingMalformedEntryDoesNotResurrectItsPreviousFields() {
        val storage = InMemorySettingsStorage()
        storage.withLock(SettingsScope.GLOBAL) {
            """{"compaction":{"reserveTokens":45,"modelOverrides":{"p/m":{"reserveTokens":90}}}}"""
        }
        val manager = SettingsManager(storage)
        manager.applyOverrides(parseSettings("""{"compaction":{"modelOverrides":{"p/m":["bad",2]}}}"""))
        val error = assertFailsWith<IllegalArgumentException> { manager.getCompactionSettings("p", "m") }
        assertEquals("Invalid compaction.modelOverrides[\"p/m\"] setting: bad,2. Expected an object.", error.message)
        manager.applyOverrides(parseSettings("""{"compaction":{"modelOverrides":{"p/m":{"keepRecentTokens":0}}}}"""))
        assertEquals(
            parseSettings("""{"enabled":true,"reserveTokens":45,"keepRecentTokens":0}"""),
            manager.getCompactionSettings("p", "m"),
        )
    }

    @Test
    fun untrustedProjectIsNeverReadEvenAfterTrustIsRevoked() {
        var reads = 0
        val storage = object : SettingsStorage {
            override fun withLock(scope: SettingsScope, transform: (String?) -> String?) {
                if (scope == SettingsScope.PROJECT) {
                    reads++
                    assertNull(transform("""{"compaction":{"reserveTokens":null}}"""))
                } else assertNull(transform(null))
            }
        }
        val manager = SettingsManager(storage)
        manager.reload()
        val defaults = manager.getCompactionSettings()
        assertEquals(0, reads)
        manager.changeProjectTrust(true)
        assertFailsWith<IllegalArgumentException> { manager.getCompactionSettings() }
        manager.applyOverrides(parseSettings("""{"compaction":{"reserveTokens":0}}"""))
        manager.changeProjectTrust(false)
        assertEquals(defaults, manager.getCompactionSettings())
        manager.reload()
        assertEquals(1, reads)
        assertTrue(manager.drainErrors().isEmpty())
    }
}
