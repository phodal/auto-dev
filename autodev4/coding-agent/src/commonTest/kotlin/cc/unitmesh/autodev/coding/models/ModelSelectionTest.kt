package cc.unitmesh.autodev.coding.models

import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.estimate.availableThinkingLevels
import cc.unitmesh.autodev.ai.estimate.effectiveLevel
import kotlinx.serialization.json.*
import kotlin.test.*

class ModelSelectionTest {
    private val first = ModelKey("one", "shared")
    private val second = ModelKey("two", "shared")
    private val third = ModelKey("two", "other")
    private val reasoning = Model(buildJsonObject { put("reasoning", true) })

    @Test fun switchUsesScopedThenModelThenGlobalThenCurrentPreference() {
        assertEquals("off", thinkingLevelForSwitch(reasoning, "high", "off", "low", "minimal"))
        assertEquals("low", thinkingLevelForSwitch(reasoning, "high", null, "low", "minimal"))
        assertEquals("minimal", thinkingLevelForSwitch(reasoning, "high", defaultLevel = "minimal"))
        assertEquals("high", thinkingLevelForSwitch(reasoning, "high"))
        assertEquals("medium", thinkingLevelForSwitch(reasoning, null))
        assertEquals("high", thinkingLevelForSwitch(reasoning, "low", scoped = "max"))
    }

    @Test fun skipsDisabledLevelsAndCyclesExtendedLevelsInOrder() {
        val model = Model(buildJsonObject {
            put("reasoning", true)
            putJsonObject("thinkingLevelMap") {
                put("low", JsonNull)
                put("max", "maximum")
                put("xhigh", "extra")
            }
        })
        assertEquals(listOf("off", "minimal", "medium", "high", "xhigh", "max"), availableThinkingLevels(model))
        assertEquals("medium", effectiveLevel(model, "low"))
        assertEquals("xhigh", nextThinkingLevel(model, "high"))
        assertEquals("max", nextThinkingLevel(model, "xhigh"))
        assertEquals("off", nextThinkingLevel(model, "max"))
        assertEquals("off", nextThinkingLevel(reasoning, "high"))
    }

    @Test fun nonReasoningModelHasNoThinkingCycle() {
        val model = Model(buildJsonObject { put("reasoning", false) })
        assertEquals(listOf("off"), availableThinkingLevels(model))
        assertEquals("off", thinkingLevelForSwitch(model, "high", scoped = "high"))
        assertNull(nextThinkingLevel(model, "off"))
    }

    @Test fun entersScopeFromEitherEndAndStopsOnTheOnlyCurrentModel() {
        assertNull(nextModelIndex(first, emptyList()))
        assertEquals(0, nextModelIndex(first, listOf(second)))
        assertNull(nextModelIndex(second, listOf(second)))
        val scope = listOf(second, third)
        assertEquals(0, nextModelIndex(first, scope))
        assertEquals(1, nextModelIndex(first, scope, backward = true))
        assertEquals(0, nextModelIndex(third, scope))
        assertEquals(1, nextModelIndex(second, scope, backward = true))
    }

    @Test fun availabilityFiltersWithoutReorderingOrLosingScopedIndices() {
        val scope = listOf(first, second, third)
        val available = listOf(third, second)
        assertEquals(1, nextModelIndex(null, scope, available = available))
        assertEquals(2, nextModelIndex(second, scope, available = available))
        assertNull(nextModelIndex(first, scope, available = emptyList()))
        assertEquals(0, nextModelIndex(first.copy(type = "image"), listOf(first)))
    }
}
