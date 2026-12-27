package cc.unitmesh.autodev.coding.settings

import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SettingsManagerTest {
    @Test
    fun concurrentSnapshotsUpdateOnlyTheirOwnNestedFields() {
        val storage = InMemorySettingsStorage()
        val first = SettingsManager(storage)
        val second = SettingsManager(storage)
        first.set(SettingsScope.GLOBAL, listOf("notices", "cacheMisses"), JsonPrimitive(true))
        second.set(SettingsScope.GLOBAL, listOf("notices", "cacheWarming"), JsonPrimitive(true))
        first.reload()
        assertEquals(
            parseSettings("""{"notices":{"cacheMisses":true,"cacheWarming":true}}"""),
            first.getSettings(),
        )
    }

    @Test
    fun corruptedConcurrentEditIsPreservedAndReported() {
        val storage = InMemorySettingsStorage()
        storage.withLock(SettingsScope.GLOBAL) { """{"theme":"dark"}""" }
        val manager = SettingsManager(storage)
        storage.withLock(SettingsScope.GLOBAL) { "[" }
        assertFalse(manager.set(SettingsScope.GLOBAL, listOf("theme"), JsonPrimitive("light")))
        assertEquals("[", storage.read(SettingsScope.GLOBAL))
        assertEquals(JsonPrimitive("dark"), manager.getSettings()["theme"])
        assertEquals(1, collectSettingsDiagnostics(manager).size)
        assertTrue(manager.drainErrors().isEmpty())
    }

    @Test
    fun projectTrustGatesResolutionAndWrites() {
        val storage = InMemorySettingsStorage()
        storage.withLock(SettingsScope.PROJECT) { """{"defaultTools":["-bash","+grep"]}""" }
        val manager = SettingsManager(storage)
        assertEquals(null, manager.getDefaultTools())
        assertFailsWith<IllegalStateException> {
            manager.set(SettingsScope.PROJECT, listOf("theme"), JsonPrimitive("dark"))
        }
        manager.changeProjectTrust(true)
        assertEquals(listOf("read", "edit", "write", "grep"), manager.getDefaultTools())
        manager.changeProjectTrust(false)
        assertEquals(null, manager.getDefaultTools())
    }

    @Test
    fun compactionOverridesMergeByFullModelKey() {
        val storage = InMemorySettingsStorage()
        storage.withLock(SettingsScope.GLOBAL) {
            """{"compaction":{"modelOverrides":{"provider/group/model":{"reserveTokens":0}}}}"""
        }
        storage.withLock(SettingsScope.PROJECT) {
            """{"compaction":{"modelOverrides":{"provider/group/model":{"keepRecentTokens":100}}}}"""
        }
        val manager = SettingsManager(storage, projectTrusted = true)
        assertEquals(
            parseSettings("""{"enabled":true,"reserveTokens":0,"keepRecentTokens":100}"""),
            manager.getCompactionSettings("provider", "group/model"),
        )
    }
}
