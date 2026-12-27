package cc.unitmesh.autodev.coding.usage

import cc.unitmesh.autodev.ai.emptyUsage
import cc.unitmesh.autodev.coding.session.SessionManager
import kotlin.test.*
import kotlinx.serialization.json.*

class UsageTotalsTest {
    private fun obj(value: String) = Json.parseToJsonElement(value).jsonObject

    private val usage = obj("""{
        "input":10,"output":20,"cacheRead":30,"cacheWrite":40,"totalTokens":105,
        "cost":{"input":0.125,"output":0.25,"cacheRead":0.5,"cacheWrite":1,"total":2}
    }""")

    @Test fun combinesReportedTotalsIndependentlyOfComponents() {
        val result = combineUsage(usage, usage)
        assertEquals(210L, result.getValue("totalTokens").jsonPrimitive.long)
        val cost = result.getValue("cost").jsonObject
        val keys = listOf("input", "output", "cacheRead", "cacheWrite", "total")
        assertEquals(listOf(0.25, 0.5, 1.0, 2.0, 4.0), keys.map { cost.getValue(it).jsonPrimitive.double })
        val totals = UsageTotals()
        totals.add(result)
        totals.add(usage)
        assertEquals(SessionTokens(30, 60, 90, 120), totals.tokens())
        assertEquals(300L, totals.tokens().total)
        assertEquals(6.0, totals.cost)
    }

    @Test fun providerMustReportBothTotals() {
        fun reported(flag: Boolean?) = buildJsonObject {
            putJsonObject("cost") {
                put("total", 1)
                if (flag != null) put("totalFromProvider", flag)
            }
        }
        val flags = listOf(true, false, null)
        for (a in flags) for (b in flags) {
            val cost = combineUsage(reported(a), reported(b)).getValue("cost").jsonObject
            assertEquals(JsonPrimitive(a == true && b == true), cost["totalFromProvider"])
        }
    }

    @Test fun retainsExplicitZeroAndOmitsUnreportedSplits() {
        val a = obj("""{"imageOutput":3,"reasoning":0}""")
        val b = obj("""{"imageOutput":4,"cacheWrite1h":1}""")
        val sum = combineUsage(a, b)
        assertEquals(JsonPrimitive(7), sum["imageOutput"])
        assertEquals(JsonPrimitive(0), sum["reasoning"])
        assertEquals(JsonPrimitive(1), sum["cacheWrite1h"])
        assertEquals(JsonPrimitive(3), combineUsage(a, usage)["imageOutput"])
        val none = combineUsage(usage, usage)
        assertFalse(listOf("imageOutput", "reasoning", "cacheWrite1h").any { it in none })
        assertEquals(a, combineUsage(null, a))
    }

    @Test fun arbitraryExtensionUsageAddsNoMessagesAndUsesWideCounters() {
        val manager = SessionManager.inMemory()
        manager.appendUsage("cache_warm", "p", "m", usage)
        manager.appendUsage("subagent", "p", "m", obj("""{"input":2147483647,"cost":{"total":1}}"""))
        val stats = getSessionStats(manager)
        assertEquals(0, stats.totalMessages)
        assertEquals(2147483657L, stats.tokens.input)
        assertEquals(3.0, stats.cost)
        assertEquals(listOf(UsageCostBreakdownEntry("p/m", 3.0, 2147483747L)),
            getUsageCostBreakdown(manager.getEntries()))
    }

    @Test fun groupsByResponseModelAndKeepsInsertionOrderForTies() {
        val manager = SessionManager.inMemory()
        manager.appendMessage(obj("""{"role":"assistant","provider":"p","model":"alias",
            "responseModel":"resolved","usage":$usage}"""))
        manager.appendUsage("cache_warm", "p", "resolved", usage)
        manager.appendUsage("other", "q", "paid", obj("""{"cost":{"total":4}}"""))
        manager.appendUsage("other", "q", "idle", emptyUsage())
        manager.appendMessage(obj("""{"role":"assistant","provider":"p","model":"free","usage":{"output":1}}"""))
        manager.appendMessage(obj("""{"role":"toolResult","usage":$usage}"""))
        manager.appendCompaction("short", null, 100, usage = usage)
        manager.branchWithSummary(null, "other", usage = usage)
        assertEquals(listOf(
            UsageCostBreakdownEntry("Tools/summaries", 6.0, 300),
            UsageCostBreakdownEntry("p/resolved", 4.0, 200),
            UsageCostBreakdownEntry("q/paid", 4.0, 0),
            UsageCostBreakdownEntry("p/free", 0.0, 1),
        ), getUsageCostBreakdown(manager.getEntries()))
        val stats = getSessionStats(manager)
        assertEquals(SessionTokens(50, 101, 150, 200), stats.tokens)
        assertEquals(14.0, stats.cost)
    }
}
