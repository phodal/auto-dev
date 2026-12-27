package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.ai.Model
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.*

class SessionCachePolicyTest {
    private fun model(adaptive: Boolean = false) = Model(buildJsonObject {
        put("api", "anthropic-messages")
        putJsonObject("compat") { put("forceAdaptiveThinking", adaptive) }
        putJsonObject("promptCache") {
            put("short", 60)
            put("long", 3600)
        }
        putJsonObject("cost") {
            put("input", 5.0)
            put("output", 25.0)
            put("cacheRead", 0.5)
            put("cacheWrite", 6.25)
        }
    })

    @Test fun onlyReplayRequestsWhoseThinkingBudgetAndCacheKeyCanBePreserved() {
        assertFalse(model().canReplayCache(reasoning = true))
        assertTrue(model().canReplayCache(reasoning = false))
        assertTrue(model(adaptive = true).canReplayCache(reasoning = true))
        assertNull(model().cacheLifetimeMs("none"))
        assertEquals(60_000.0, model().cacheLifetimeMs("short"))
        assertEquals(3_600_000.0, model().cacheLifetimeMs("long"))
    }

    @Test fun reserveMarginsAndLimitIdleWarming() {
        val plan = CacheSchedule(model(), 60_000.0, startedAt = 500.0)
        assertEquals(50_500.0, plan.nextAt)
        assertNull(plan.expired(55_500.0))
        assertEquals("cache refresh deadline missed", plan.expired(55_501.0))
        plan.reschedule(1_760_000.0)
        assertNull(plan.expired(1_760_000.0))
        plan.idle = true
        assertEquals("30-minute idle safety limit reached", plan.expired(1_760_000.0))
    }

    @Test fun idleDiscountCanTurnAProfitableRefreshIntoALoss() {
        val plan = CacheSchedule(model(), 300_000.0, startedAt = 0.0)
        val active = plan.evaluate(100_000.0)
        assertEquals(0.575, active.missCost, 1e-9)
        assertEquals(0.050025, active.warmCost, 1e-9)
        assertEquals("warm", active.action)
        plan.idle = true
        assertEquals("stop", plan.evaluate(100_000.0).action)
        assertFalse(plan.evaluate(0.0).available)
    }
}
