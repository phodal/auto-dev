package cc.unitmesh.autodev.coding.prompt

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.Transcript
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.coding.resources.Skill
import kotlinx.serialization.json.*
import kotlin.test.*

class SystemPromptTest {
    private fun system(sections: JsonObject) = Message(buildJsonObject {
        put("role", "system")
        put("content", "")
        put("sections", sections)
    })

    @Test
    fun turnPatchReplaysChangesAndDeletesStaleSections() {
        val initial = BuildSystemPromptOptions(
            cwd = "C:\\repo", model = Model("first", "local", "chat"), appendSystemPrompt = "Temporary",
        )
        val next = initial.copy(
            model = Model("second", "local", "chat"), appendSystemPrompt = "", sections = mapOf("task" to "Review"),
        )
        val before = buildSystemPromptSections(initial)
        val after = buildSystemPromptSections(next)
        assertEquals(listOf("preamble", "tools", "rules", "addendum", "model", "cwd"), before.keys.toList())
        assertEquals("<cwd>\nC:/repo\n</cwd>", before.string("cwd"))
        val patch = assertNotNull(diffSystemPromptSections(before, after))
        assertEquals(listOf("model", "task", "addendum"), patch.keys.toList())
        assertEquals(JsonNull, patch["addendum"])
        val history = listOf(system(before), system(patch))
        assertEquals(buildSystemPrompt(next), Transcript.systemPrompt(history))
        val replayed = assertNotNull(Transcript.currentSystem(history)).fields.getValue("sections").jsonObject
        assertNull(diffSystemPromptSections(replayed, after))
    }

    @Test
    fun hidingReaderUpdatesGuidanceAndRetainsReachableSkills() {
        val options = BuildSystemPromptOptions(
            cwd = "/repo", selectedTools = listOf("read", "run"),
            toolSnippets = mapOf("read" to "Open a file", "run" to "Run a task"),
            toolGuidelines = mapOf("read" to listOf("Read first.")),
            skills = listOf(Skill("review", "Review changes", "/review/SKILL.md", "/review")),
        )
        val before = buildSystemPromptSections(options)
        val hidden = buildSystemPromptSections(options.copy(hiddenTools = listOf("read")))
        val patch = assertNotNull(diffSystemPromptSections(before, hidden))
        assertEquals(setOf("tools", "rules", "skills"), patch.keys)
        assertEquals("<tools>\n- run: Run a task\n</tools>", patch.string("tools"))
        assertContains(patch.getValue("skills").jsonPrimitive.content, "\nLoad a skill's file")
        val removed = buildSystemPromptSections(options.copy(selectedTools = listOf("run")))
        assertEquals(JsonObject(mapOf("skills" to JsonNull)), diffSystemPromptSections(hidden, removed))
    }

    @Test
    fun forcedTextDoesNotChangeTheReplayableSections() {
        val options = BuildSystemPromptOptions(cwd = "/repo", customPrompt = "Custom")
        val forced = options.copy(forceSystemPrompt = "")
        assertEquals(SystemPromptState(""), buildSystemPromptState(forced))
        assertNull(diffSystemPromptSections(buildSystemPromptSections(options), buildSystemPromptSections(forced)))
    }
}
