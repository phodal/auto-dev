package cc.unitmesh.autodev.coding.tools

import kotlinx.serialization.json.*
import kotlin.test.*

class ToolSelectionPlanTest {
    private val defaults = listOf("read", "bash", "edit", "write")
    private val catalog = (defaults + listOf("grep", "grep.other", "external", "optional")).map {
        ToolAccess(it, defaultActive = it != "optional")
    }
    private val mcp = listOf(
        ToolAccess("read"), ToolAccess("codemode", defaultActive = false),
        ToolAccess("tool_search", defaultActive = false),
        ToolAccess("mcp__docs__search", Exposure.DEFERRED),
        ToolAccess("mcp__docs__fail", Exposure.DIRECT),
        ToolAccess("mcp__docs__shot", Exposure.DIRECT),
        ToolAccess("list_mcp_resources"), ToolAccess("read_mcp_resource"),
    )

    @Test fun suppressionAndModifiersUseSeparateRegistrationAndActivationRules() {
        val builtin = ToolSelectionPlan(noTools = "builtin")
        assertNull(builtin.allowed)
        assertEquals(listOf("external"), builtin.refresh(builtin.startup(defaults), catalog, listOf("external")))
        val disabled = ToolSelectionPlan(noTools = "all")
        assertEquals(emptyList(), disabled.allowed)
        assertEquals(emptyList(), disabled.select(catalog, emptyList(), defaults))
        val added = ToolSelectionPlan(listOf("+optional", "+read", "-read"), "all")
        assertEquals(listOf("optional"), added.select(catalog, emptyList(), added.startup(defaults)))
        val modified = ToolSelectionPlan(listOf("+grep", "-write"))
        assertNull(modified.allowed)
        assertEquals(listOf("read", "bash", "edit", "grep"), modified.startup(null))
        assertEquals(listOf("grep"), modified.startup(emptyList()))
    }

    @Test fun exclusionsWinAndNamedInactiveToolsCanActivateOnRegistration() {
        val plan = ToolSelectionPlan(listOf("grep*", "opt*"), excluded = listOf("*.other"))
        val names = plan.refresh(emptyList(), catalog, emptyList())
        assertEquals(listOf("grep", "optional"), plan.select(catalog, emptyList(), names))
        assertEquals(emptyList(), plan.select(catalog, names, listOf("read", "grep.other")))
        assertFailsWith<IllegalArgumentException> { ToolSelectionPlan(listOf("read", "+grep")) }
        assertFailsWith<IllegalArgumentException> { ToolSelectionPlan(listOf("-gr*")) }
    }

    @Test fun reloadOnlyAddsNewDefaultsAndNeverWidensExplicitLimits() {
        val plan = ToolSelectionPlan(listOf("-write"), excluded = listOf("grep"))
        val active = listOf("read", "edit")
        val next = listOf("bash", "grep", "write", "optional")
        assertEquals(active + "optional", plan.reload(active, null, next))
        assertEquals(active, ToolSelectionPlan(listOf("read", "edit")).reload(active, null, next))
        assertEquals(emptyList(), ToolSelectionPlan(noTools = "builtin").reload(emptyList(), null, next))
    }

    @Test fun pendingBranchToolsRespectLaterUserChanges() {
        val branch = listOf(Json.parseToJsonElement(
            """{"type":"message","message":{"role":"system","toolsAdded":[{"name":"read"},{"name":"optional"}]}}"""
        ).jsonObject)
        val plan = ToolSelectionPlan()
        val before = catalog.filterNot { it.name == "optional" }
        val restored = assertNotNull(plan.restore(branch, emptyList()))
        val selected = plan.select(before, emptyList(), restored)
        assertEquals(listOf("read"), selected)
        assertEquals(restored, plan.refresh(selected, catalog, emptyList()))
        plan.select(before, selected, listOf("edit"))
        assertEquals(listOf("edit"), plan.refresh(listOf("edit"), catalog, emptyList()))
    }

    @Test fun unnamedMcpToolsStayRegisteredWithoutWideningDeclarations() {
        val plan = ToolSelectionPlan(allowedToolNames = listOf("read", "codemode"))
        assertEquals(listOf("read", "codemode"), plan.allowed)
        assertTrue(plan.registers("mcp__docs__search"))
        assertTrue(plan.registers("list_mcp_resources"))
        assertFalse(plan.registers("bash"))
        assertTrue(plan.activatable("read", Exposure.DIRECT, false))
        assertFalse(plan.activatable("mcp__docs__fail", Exposure.DIRECT, true))
        assertFalse(plan.activatable("mcp__docs__search", Exposure.DEFERRED, false))
        assertTrue(plan.activatable("mcp__docs__search", Exposure.DEFERRED, true))
        assertEquals(listOf("read", "codemode"), plan.select(mcp, emptyList(), listOf("read", "codemode", "mcp__docs__fail")))
        val search = ToolSelectionPlan(allowedToolNames = listOf("tool_search"))
        assertEquals(
            listOf("tool_search", "mcp__docs__search"),
            search.select(mcp, listOf("tool_search"), listOf("tool_search", "mcp__docs__search", "mcp__docs__fail")),
        )
    }

    @Test fun emptyAllowlistAndMcpPatternsKeepRegistrationClosed() {
        val none = ToolSelectionPlan(allowedToolNames = emptyList())
        assertEquals(emptyList(), none.allowed)
        assertFalse(none.registers("read"))
        assertFalse(none.registers("mcp__docs__search"))
        assertEquals(emptyList(), none.select(mcp, emptyList(), listOf("read", "mcp__docs__search")))
        val named = ToolSelectionPlan(allowedToolNames = listOf("codemode", "mcp__docs__s*"), excluded = listOf("mcp__docs__f*"))
        assertTrue(named.registers("mcp__docs__search"))
        assertTrue(named.registers("mcp__docs__shot"))
        assertFalse(named.registers("mcp__docs__fail"))
        assertFalse(named.registers("list_mcp_resources"))
        val excluded = ToolSelectionPlan(allowedToolNames = listOf("codemode"), excluded = listOf("mcp__docs__f*"))
        assertTrue(excluded.registers("mcp__docs__search"))
        assertFalse(excluded.registers("mcp__docs__fail"))
    }

    @Test fun restoredDeferredToolsStayPendingUntilClearedOrReplaced() {
        val branch = listOf(Json.parseToJsonElement(
            """{"type":"message","message":{"role":"system","toolsAdded":[{"name":"tool_search"},{"name":"mcp__docs__search"}]}}"""
        ).jsonObject)
        val plan = ToolSelectionPlan(usesDefaults = true)
        val before = mcp.filterNot { it.name == "mcp__docs__search" } + ToolAccess("loader")
        val restored = assertNotNull(plan.restore(branch, emptyList()))
        val selected = plan.select(before, emptyList(), restored, userChange = false)
        assertEquals(listOf("tool_search"), selected)
        val withLoader = plan.select(before, selected, selected + "loader")
        assertEquals(listOf("tool_search", "loader"), withLoader)
        assertEquals(
            listOf("tool_search", "loader", "mcp__docs__search"),
            plan.select(mcp + ToolAccess("loader"), withLoader, plan.refresh(withLoader, mcp + ToolAccess("loader"), emptyList()), userChange = false),
        )
        val late = ToolSelectionPlan(usesDefaults = true)
        late.restore(branch, emptyList())
        late.select(before, emptyList(), restored, userChange = false)
        late.clearPending()
        assertEquals(listOf("tool_search"), late.select(mcp, listOf("tool_search"), late.refresh(listOf("tool_search"), mcp, emptyList()), userChange = false))
        val dropped = ToolSelectionPlan(usesDefaults = true)
        dropped.restore(branch, emptyList())
        dropped.select(before, listOf("tool_search"), listOf("read"))
        assertEquals(listOf("read"), dropped.refresh(listOf("read"), mcp, emptyList()))
    }
}
