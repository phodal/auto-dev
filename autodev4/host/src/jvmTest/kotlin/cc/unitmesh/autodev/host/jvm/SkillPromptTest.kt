package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.host.Effect
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SkillPromptTest {
    private val model = Model("fixture", "local", "test")
    private val echo = ModelStream { request, _ ->
        val user = request.messages.last { it.role == "user" }
        Message.assistant(model, listOf(textBlock(user.text)))
    }
    private val header = "---\nname: review\ndescription: Review changes\n---\n"
    private val command = "/skill:review file.txt"

    private fun workspace(test: suspend (root: Path, home: Path, skill: Path) -> Unit) = runTest {
        val dir = Files.createTempDirectory("autodev3-skills-").toRealPath()
        try {
            val root = Files.createDirectory(dir.resolve("repo"))
            val skill = Files.createDirectories(root.resolve(".autodev3/skills/checks")).resolve("SKILL.md")
            Files.writeString(skill, header + "Original")
            val prompts = Files.createDirectories(root.resolve(".autodev3/prompts"))
            Files.writeString(prompts.resolve("check.md"), "Check $1")
            test(root, dir.resolve("sessions"), skill)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private suspend fun LocalCodingAgent.sent(text: String) = prompt(text).messages.last { it.role == "assistant" }.text

    @Test
    fun usesCurrentFileAtDiscoveredPathAndStillExpandsTemplates() = workspace { root, home, skill ->
        LocalCodingAgent.open(root, home, model, echo).use { agent ->
            Files.writeString(skill, header + "Updated")
            val expected = "<skill name=\"review\" location=\"$skill\">\n" +
                "References are relative to ${skill.parent}.\n\nUpdated\n</skill>\n\nfile.txt"
            assertEquals(expected, agent.sent(command))
            assertContains(agent.runtime.state.systemPrompt, "<name>review</name>")
            assertEquals("Check file.txt", agent.sent("/check file.txt"))

            Files.delete(skill)
            assertEquals(command, agent.sent(command))
            Files.writeString(skill.parent.resolveSibling("late.md"), "---\nname: late\ndescription: New\n---\nLate")
            assertEquals("/skill:late", agent.sent("/skill:late"))
        }
    }

    @Test
    fun disabledResourcesOrMissingReadCapabilitySkipBothKinds() = workspace { root, home, _ ->
        for ((enabled, effects) in listOf(false to setOf(Effect.READ), true to emptySet<Effect>())) {
            LocalCodingAgent.open(root, home, model, echo, effects = effects, loadProjectResources = enabled).use { agent ->
                assertEquals(command, agent.sent(command))
                assertFalse(agent.runtime.state.systemPrompt.contains("<available_skills>"))
                assertEquals("/check file.txt", agent.sent("/check file.txt"))
            }
        }
    }

    @Test
    fun replacingSkillOrParentWithOutsideLinkKeepsOriginalCommand() = workspace { root, home, skill ->
        if (java.io.File.separatorChar != '/') return@workspace
        val outside = Files.createDirectory(root.resolveSibling("outside"))
        val other = Files.writeString(outside.resolve("SKILL.md"), header + "Outside")
        LocalCodingAgent.open(root, home, model, echo).use { agent ->
            Files.delete(skill)
            Files.createSymbolicLink(skill, other)
            assertEquals(command, agent.sent(command))
            Files.delete(skill)
            Files.delete(skill.parent)
            Files.createSymbolicLink(skill.parent, outside)
            assertEquals(command, agent.sent(command))
            Files.delete(skill.parent)
        }
    }
}
