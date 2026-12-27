package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.estimate.availableThinkingLevels
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.coding.session.SessionManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class VirtualModelsTest {
    private val small = physical("faux", "small")
    private val large = physical("faux", "large")
    private val virtual = createVirtualModel(VirtualModelSpec("router", "auto", "Auto", listOf("low", "high")))

    @Test
    fun looksUpOnlyTheLastModelChange() {
        val physical = select { session ->
            session.appendModelChange(small.provider, small.id)
            repeat(100) { session.appendMessage(assistant(large)) }
        }
        assertEquals(BranchSelection("faux", "large"), physical.first)
        assertEquals(listOf("faux/small"), physical.second)

        val routed = select { session ->
            session.appendModelChange(small.provider, small.id)
            session.appendMessage(assistant(small))
            session.appendModelChange(virtual.provider, virtual.id)
            repeat(100) { session.appendMessage(assistant(large)) }
        }
        assertEquals(BranchSelection("router", "auto"), routed.first)
        assertEquals(listOf("router/auto"), routed.second)
    }

    @Test
    fun lastModelChangeWinsWithoutALaterResponse() {
        val result = select { session ->
            session.appendModelChange(virtual.provider, virtual.id)
            session.appendMessage(assistant(small))
            session.appendModelChange(small.provider, small.id)
        }
        assertEquals(BranchSelection("faux", "small"), result.first)
        assertEquals(emptyList(), result.second)
    }

    @Test
    fun latestPhysicalResponseWinsWithoutAModelChange() {
        val failed = assistant(virtual, "error")
        val result = select { session ->
            session.appendMessage(assistant(small))
            session.appendMessage(assistant(large))
            session.appendMessage(failed)
        }
        assertEquals(BranchSelection("faux", "large"), result.first)
        assertEquals(emptyList(), result.second)
    }

    @Test
    fun unregisteredVirtualSelectionFallsBackToTheLastPhysicalResponse() {
        val session = SessionManager.inMemory()
        session.appendModelChange(virtual.provider, virtual.id)
        session.appendMessage(assistant(large))
        val lookups = mutableListOf<String>()
        val selection = getBranchSelection(session.getBranch()) { provider, modelId ->
            lookups += "$provider/$modelId"
            null
        }
        assertEquals(BranchSelection("faux", "large"), selection)
        assertEquals(listOf("router/auto"), lookups)
    }

    @Test
    fun latestSuccessfulResponseKeepsIdentityAndSkipsFailures() {
        val first = assistant(small)
        val failed = assistant(large, "error")
        val aborted = assistant(large, "aborted")
        val messages = listOf(first, failed, aborted)
        assertSame(first, findLatestResponse(messages))
        assertNull(findLatestResponse(listOf(failed, aborted)))
    }

    @Test
    fun latestMatchingRouterStateKeepsIdentity() {
        val first = buildJsonObject { put("turns", 1) }
        val second = buildJsonObject { put("turns", 2) }
        val other = buildJsonObject { put("turns", 9) }
        val branch = listOf(
            stateEntry("router", "auto", first),
            stateEntry("router", "other", other),
            stateEntry("router", "auto", second),
        )
        assertSame(second, getVirtualModelState(branch, "router", "auto"))
        assertSame(other, getVirtualModelState(branch, "router", "other"))
        assertNull(getVirtualModelState(branch, "faux", "small"))
    }

    @Test
    fun createVirtualModelDefaultsAndThinkingMapMatchCatalogUse() {
        val defaults = createVirtualModel(VirtualModelSpec("router", "auto", "Auto"))
        assertEquals(VIRTUAL_MODEL_API, defaults.api)
        assertEquals("0", defaults.fields.string("contextWindow"))
        assertEquals(listOf("off"), availableThinkingLevels(defaults))
        assertEquals(listOf("low", "high"), availableThinkingLevels(virtual))
        assertTrue(isVirtualModel(virtual))
        assertFalse(isVirtualModel(small))
    }

    private fun select(build: (SessionManager) -> Unit): Pair<BranchSelection?, List<String>> {
        val session = SessionManager.inMemory()
        build(session)
        val lookups = mutableListOf<String>()
        val catalog = mapOf(
            "faux/small" to small,
            "faux/large" to large,
            "router/auto" to virtual,
        )
        val selection = getBranchSelection(session.getBranch()) { provider, modelId ->
            lookups += "$provider/$modelId"
            catalog["$provider/$modelId"]
        }
        return selection to lookups
    }

    private fun physical(provider: String, id: String) = Model(buildJsonObject {
        put("provider", provider)
        put("id", id)
        put("api", "faux")
    })

    private fun assistant(model: Model, stopReason: String = "stop") = buildJsonObject {
        put("role", "assistant")
        put("api", model.api)
        put("provider", model.provider)
        put("model", model.id)
        put("stopReason", stopReason)
    }

    private fun stateEntry(provider: String, modelId: String, state: JsonObject) = buildJsonObject {
        put("type", "custom")
        put("customType", VIRTUAL_MODEL_STATE_ENTRY)
        put("data", buildJsonObject {
            put("provider", provider)
            put("modelId", modelId)
            put("state", state)
        })
    }
}
