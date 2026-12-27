package cc.unitmesh.autodev.coding.tools

import kotlinx.serialization.json.*
import kotlin.test.*

class ToolSelectionPlanTest {
    private val defaults = listOf("read", "bash", "edit", "write")
    private val catalog = (defaults + listOf("grep", "grep.other", "external", "optional")).map {
        ToolAccess(it, defaultActive = it != "optional")
    }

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
}
