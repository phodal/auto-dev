package cc.unitmesh.autodev.coding.tools

import cc.unitmesh.autodev.ai.ToolDeclaration
import cc.unitmesh.autodev.ai.Transcript
import kotlinx.serialization.json.JsonObject
import kotlin.test.*

class ToolSelectionTest {
    @Test fun capabilitiesAreBoundEvenForNestedToolsAndReorderingIsStable() {
        val tools = listOf(
            ToolAccess("read"), ToolAccess("read.other", Exposure.DEFERRED),
            ToolAccess("read.denied", Exposure.CODEMODE), ToolAccess("readHidden", Exposure.HIDDEN),
            ToolAccess("call", Exposure.MODEL_ONLY), ToolAccess("write")
        )
        val selection = ToolSelection(listOf("read*", "call"), listOf("read.denied"))
        val active = selection.select(tools, listOf("call", "read"), listOf("read", "readHidden", "call", "unknown", "write"))
        assertEquals(listOf("call", "read"), active)
        assertEquals(listOf("read", "read.other"), selection.callable(tools, active))
        assertFalse(ToolSelection(emptyList()).allows("read"))
        assertFalse(ToolSelection(listOf("read.*")).allows("readFile"))
        assertTrue(ToolSelection(listOf("read.*")).allows("read.file"))
    }

    @Test fun hidingDeclarationsNeverChangesTheOriginalTranscript() {
        val declarations = listOf("read", "run").map { ToolDeclaration(it, it, JsonObject(emptyMap())) }
        val history = listOf(assertNotNull(Transcript.initial("system", declarations)))
        val projected = hideToolDeclarations(history, setOf("read"))
        assertEquals(setOf("run"), Transcript.tools(projected).keys)
        assertEquals(setOf("read", "run"), Transcript.tools(history).keys)
        assertEquals("system", Transcript.systemPrompt(projected))
    }
}
