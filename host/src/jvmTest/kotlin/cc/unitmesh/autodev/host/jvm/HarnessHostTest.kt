package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.ToolCall
import cc.unitmesh.autodev.ai.ToolDeclaration
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.plugins.HostPlugin
import cc.unitmesh.autodev.host.plugins.PluginGrant
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HarnessHostTest {
    private val model = Model("fixture", "local", "test")
    private val echo = ModelStream { request, _ ->
        val user = request.messages.last { it.role == "user" }
        Message.assistant(model, listOf(textBlock(user.text)))
    }
    private val skillHeader = "---\nname: review\ndescription: Review changes\n---\n"

    private fun workspace(test: suspend (root: Path, home: Path, parent: Path) -> Unit) = runTest {
        val dir = Files.createTempDirectory("autodev3-harness-").toRealPath()
        try {
            test(Files.createDirectory(dir.resolve("repo")), dir.resolve("sessions"), dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private suspend fun LocalCodingAgent.promptText(text: String = "hello"): String {
        prompt(text)
        return runtime.state.systemPrompt
    }

    private fun normalize(prompt: String, root: Path, harness: Path? = null): String {
        var text = prompt.replace('\\', '/')
        val skill = root.resolve(".autodev3/skills/checks/SKILL.md").toString().replace('\\', '/')
        text = text.replace(skill, skillVirtualPath("review"))
        if (harness != null) text = text.replace(harness.toString().replace('\\', '/'), "<harness>")
        return text.replace(root.toString().replace('\\', '/'), "<workspace>")
    }

    @Test
    fun exportedH0RemountsToTheSameDefaultPromptToolsAndSkills() = workspace { root, home, parent ->
        val skill = Files.createDirectories(root.resolve(".autodev3/skills/checks")).resolve("SKILL.md")
        Files.writeString(skill, skillHeader + "Original skill body")
        val output = parent.resolve("h0")
        exportExecutionHarness(HarnessExportRequest(root, output, runtime = "test"))
        val manifest = Files.readString(output.resolve("manifest.json"))
        assertContains(manifest, "\"mode\": \"default\"")
        assertFalse(manifest.contains(root.toString()))
        assertFalse(manifest.contains("apiKey"))
        assertEquals(
            "Use read to examine files instead of cat or sed.\n",
            Files.readString(output.resolve("tools/read.md")),
        )
        assertTrue(Files.isRegularFile(output.resolve("skills/review/SKILL.md")))
        assertFalse(Files.exists(output.resolve("tools/edit.md")))

        lateinit var baseline: String
        LocalCodingAgent.open(root, home, model, echo).use { agent ->
            baseline = agent.promptText()
            assertContains(baseline, "You are AutoDev")
            assertContains(baseline, "<tools>")
            assertContains(baseline, "<name>review</name>")
        }
        LocalCodingAgent.open(root, parent.resolve("mounted"), model, echo, harnessDir = output).use { agent ->
            val mounted = agent.promptText()
            assertEquals(normalize(baseline, root), normalize(mounted, root, output))
            assertContains(mounted, skillVirtualPath("review"))
            assertFalse(mounted.contains(output.toString()))
            val snapshot = agent.harnessSnapshot()
            assertEquals(JsonPrimitive(true), snapshot["mounted"])
            assertEquals(JsonPrimitive("test"), snapshot["exportRuntime"])
            assertEquals("default", snapshot["mode"]!!.jsonPrimitive.content)
            assertTrue(snapshot["tools"]!!.jsonArray.any { it.jsonPrimitive.content == "read" })
            val skill = snapshot["skills"]!!.jsonArray.single().jsonObject
            assertEquals("review", skill["name"]!!.jsonPrimitive.content)
            assertEquals(sha256(Files.readString(output.resolve("skills/review/SKILL.md"))), skill["sha256"]!!.jsonPrimitive.content)
            assertFalse(skill.containsKey("description"))
            assertFalse(skill.containsKey("location"))
            assertFalse(snapshot.toString().contains(root.toString()))
            assertFalse(snapshot.toString().contains("Original skill body"))
            assertFalse(snapshot.toString().contains("baseUrl"))
            assertFalse(snapshot.toString().contains("Authorization"))
        }
        LocalCodingAgent.open(root, parent.resolve("plain"), model, echo).use { agent ->
            val snapshot = agent.harnessSnapshot()
            assertEquals("default", snapshot["mode"]!!.jsonPrimitive.content)
            val digest = snapshot["skills"]!!.jsonArray.single().jsonObject["sha256"]!!.jsonPrimitive.content
            assertEquals(sha256(Files.readString(skill)), digest)
            assertFalse(digest == sha256("Review changes"))
        }
    }

    @Test
    fun remountKeepsOriginalSkillOrderWhenFolderNamesDiffer() = workspace { root, home, parent ->
        Files.createDirectories(root.resolve(".autodev3/skills/aaa")).resolve("SKILL.md")
            .also { Files.writeString(it, "---\nname: zeta\ndescription: First folder\n---\nZeta") }
        Files.createDirectories(root.resolve(".autodev3/skills/zzz")).resolve("SKILL.md")
            .also { Files.writeString(it, "---\nname: alpha\ndescription: Second folder\n---\nAlpha") }
        lateinit var baseline: String
        LocalCodingAgent.open(root, home, model, echo).use { agent ->
            baseline = agent.promptText()
            assertTrue(baseline.indexOf("<name>zeta</name>") < baseline.indexOf("<name>alpha</name>"))
        }
        val output = parent.resolve("order-h0")
        exportExecutionHarness(HarnessExportRequest(root, output))
        assertEquals(listOf("zeta", "alpha"), Json.parseToJsonElement(Files.readString(output.resolve("manifest.json")))
            .jsonObject["skills"]!!.jsonArray.map { it.jsonPrimitive.content })
        LocalCodingAgent.open(root, parent.resolve("order-mounted"), model, echo, harnessDir = output).use { agent ->
            val mounted = agent.promptText()
            assertTrue(mounted.indexOf("<name>zeta</name>") < mounted.indexOf("<name>alpha</name>"))
            assertEquals(
                baseline.replace(root.resolve(".autodev3/skills/aaa/SKILL.md").toString(), skillVirtualPath("zeta"))
                    .replace(root.resolve(".autodev3/skills/zzz/SKILL.md").toString(), skillVirtualPath("alpha"))
                    .replace(root.toString(), "<workspace>"),
                mounted.replace(root.toString(), "<workspace>"),
            )
        }
    }

    @Test
    fun customProjectPromptKeepsCustomModeAndDoesNotUseCustomPromptForDefault() = workspace { root, home, parent ->
        Files.writeString(root.resolve("AGENTS.md"), "project instructions")
        Files.createDirectories(root.resolve(".autodev3"))
        Files.writeString(root.resolve(".autodev3/SYSTEM.md"), "You are a helpful assistant.")
        Files.writeString(root.resolve(".autodev3/APPEND_SYSTEM.md"), "Additional instructions.")
        val output = parent.resolve("custom-h0")
        exportExecutionHarness(
            HarnessExportRequest(root, output, loadProjectContext = true, runtime = "test"),
        )
        assertContains(Files.readString(output.resolve("manifest.json")), "\"mode\": \"custom\"")
        assertEquals("You are a helpful assistant.", Files.readString(output.resolve("preamble.md")))
        assertEquals("Additional instructions.", Files.readString(output.resolve("addendum.md")))

        lateinit var baseline: String
        LocalCodingAgent.open(root, home, model, echo, loadProjectContext = true).use { agent ->
            baseline = agent.promptText()
            assertContains(baseline, "You are a helpful assistant.")
            assertFalse(baseline.contains("<tools>"))
            assertContains(baseline, "Additional instructions.")
            assertContains(baseline, "project instructions")
            assertEquals("custom", agent.harnessSnapshot()["mode"]!!.jsonPrimitive.content)
        }
        LocalCodingAgent.open(
            root, parent.resolve("custom-mounted"), model, echo,
            loadProjectContext = true, harnessDir = output,
        ).use { agent ->
            val mounted = agent.promptText()
            assertEquals(normalize(baseline, root), normalize(mounted, root, output))
            assertContains(mounted, "You are a helpful assistant.")
            assertFalse(mounted.contains("You are AutoDev"))
            assertFalse(mounted.contains("<tools>"))
            assertEquals("custom", agent.harnessSnapshot()["mode"]!!.jsonPrimitive.content)
        }
        LocalCodingAgent.open(
            root, parent.resolve("explicit"), model, echo,
            systemPrompt = "Literal system prompt.", loadProjectContext = true, harnessDir = output,
        ).use { agent ->
            val prompt = agent.promptText()
            assertContains(prompt, "Literal system prompt.")
            assertFalse(prompt.contains("You are a helpful assistant."))
            assertEquals("custom", agent.harnessSnapshot()["mode"]!!.jsonPrimitive.content)
        }

        val edited = parent.resolve("edited-default")
        exportExecutionHarness(HarnessExportRequest(root, edited))
        Files.writeString(edited.resolve("preamble.md"), "Edited default preamble.")
        LocalCodingAgent.open(root, parent.resolve("edited-home"), model, echo, harnessDir = edited).use { agent ->
            val prompt = agent.promptText()
            assertContains(prompt, "Edited default preamble.")
            assertContains(prompt, "<tools>")
            assertContains(prompt, "<rules>")
            assertFalse(prompt.contains("You are AutoDev"))
        }
    }

    @Test
    fun mountedSectionsAreFrozenForTheSessionAndNeverWrittenToProjectMemory() = workspace { root, home, parent ->
        val output = parent.resolve("candidate")
        exportExecutionHarness(HarnessExportRequest(root, output))
        val changed = mapOf(
            "addendum" to "Plan the edits.",
            "guardrails" to "Limit rereads.",
            "memory" to "Check units.",
        )
        for ((section, text) in changed) Files.writeString(output.resolve("$section.md"), text)
        LocalCodingAgent.open(root, home, model, echo, harnessDir = output).use { agent ->
            Files.writeString(output.resolve("memory.md"), "A later candidate.")
            val prompt = agent.promptText()
            val snapshot = agent.harnessSnapshot()
            for ((section, text) in changed) {
                val rendered = "<$section>\n$text\n</$section>"
                assertContains(prompt, rendered)
                assertEquals(JsonPrimitive(sha256(rendered)), snapshot["digests"]!!.jsonObject[section])
                assertFalse(snapshot.toString().contains(text))
            }
            assertFalse(prompt.contains("A later candidate."))
        }
        LocalCodingAgent.open(root, parent.resolve("unmounted"), model, echo).use { agent ->
            val prompt = agent.promptText()
            assertTrue(changed.values.none { it in prompt })
        }
        Files.list(root).use { files -> assertEquals(0L, files.count()) }
    }

    @Test
    fun mountedSkillIsReadableThroughTheReadToolAndHostFilesStayClosed() = workspace { root, home, parent ->
        Files.writeString(root.resolve("notes.txt"), "workspace notes")
        val skill = Files.createDirectories(root.resolve(".autodev3/skills/checks")).resolve("SKILL.md")
        Files.writeString(skill, skillHeader + "Live workspace skill")
        val output = parent.resolve("skill-h0")
        exportExecutionHarness(HarnessExportRequest(root, output))
        Files.writeString(output.resolve("skills/review/SKILL.md"), skillHeader + "Mounted skill body")
        Files.writeString(skill, skillHeader + "Changed after export")
        val secret = Files.writeString(parent.resolve("secret.txt"), "outside-secret")

        val requests = mutableListOf<String>()
        val stream = ModelStream { request, _ ->
            requests += request.messages.joinToString("\n") { it.text }
            when (requests.size) {
                1 -> Message.assistant(
                    model,
                    listOf(ToolCall("c1", "read", buildJsonObject { put("path", skillVirtualPath("review")) }).fields),
                    StopReason.TOOL_USE,
                )
                2 -> Message.assistant(
                    model,
                    listOf(ToolCall("c2", "read", buildJsonObject { put("path", output.resolve("preamble.md").toString()) }).fields),
                    StopReason.TOOL_USE,
                )
                3 -> Message.assistant(
                    model,
                    listOf(ToolCall("c3", "write", buildJsonObject {
                        put("path", skillVirtualPath("review"))
                        put("content", "mutated")
                    }).fields),
                    StopReason.TOOL_USE,
                )
                else -> Message.assistant(model, listOf(textBlock("done")))
            }
        }
        LocalCodingAgent.open(
            root, home, model, stream, effects = setOf(Effect.READ, Effect.WRITE), harnessDir = output,
        ).use { agent ->
            val run = agent.prompt("read skill")
            val results = run.messages.filter { it.role == "toolResult" }
            assertContains(results[0].text, "Mounted skill body")
            assertFalse(results[0].text.contains("Changed after export"))
            assertEquals(JsonPrimitive(true), results[1].fields["isError"])
            assertFalse(results[1].text.contains("You are AutoDev"))
            assertEquals(JsonPrimitive(true), results[2].fields["isError"])
            assertEquals("Live workspace skill".let { skillHeader + "Changed after export" }, Files.readString(skill))
            assertEquals("outside-secret", Files.readString(secret))
            assertContains(agent.prompt("/skill:review").messages.last { it.role == "user" }.text, "Mounted skill body")
        }
        val files = HarnessFileOperations(JvmFileOperations(root), mapOf(skillVirtualPath("review") to "mapped"))
        val context = OperationContext("t", cc.unitmesh.autodev.ai.AbortSignal())
        assertEquals("mapped", files.read(skillVirtualPath("review"), context))
        assertFails { files.write(skillVirtualPath("review"), "no", null, context) }
        assertFails { files.read(secret.toString(), context) }
    }

    @Test
    fun noResourcesAndMissingReadKeepSkillsOutAndWriteFlagsDoNotChangeOnMount() = workspace { root, home, parent ->
        Files.createDirectories(root.resolve(".autodev3/skills/checks")).resolve("SKILL.md")
            .also { Files.writeString(it, skillHeader + "Hidden") }
        val empty = parent.resolve("empty-h0")
        exportExecutionHarness(HarnessExportRequest(root, empty, loadProjectResources = false))
        assertFalse(Files.exists(empty.resolve("skills/review")))
        LocalCodingAgent.open(
            root, home, model, echo, loadProjectResources = false, harnessDir = empty,
        ).use { agent ->
            val prompt = agent.promptText()
            assertFalse(prompt.contains("<available_skills>"))
            assertEquals("/skill:review", agent.prompt("/skill:review").messages.last { it.role == "user" }.text)
        }

        val withSkills = parent.resolve("skills-h0")
        exportExecutionHarness(HarnessExportRequest(root, withSkills))
        val sneak = ModelStream { request, _ ->
            if (request.messages.none { it.role == "toolResult" }) {
                Message.assistant(
                    model,
                    listOf(ToolCall("c1", "read", buildJsonObject { put("path", skillVirtualPath("review")) }).fields),
                    StopReason.TOOL_USE,
                )
            } else Message.assistant(model, listOf(textBlock("done")))
        }
        LocalCodingAgent.open(
            root, parent.resolve("no-resources-mounted"), model, sneak,
            loadProjectResources = false, harnessDir = withSkills,
        ).use { agent ->
            val run = agent.prompt("read hidden skill")
            assertFalse(agent.runtime.state.systemPrompt.contains("<available_skills>"))
            val result = run.messages.single { it.role == "toolResult" }
            assertEquals(JsonPrimitive(true), result.fields["isError"])
            assertFalse(result.text.contains("Hidden"))
            assertEquals("/skill:review", agent.prompt("/skill:review").messages.last { it.role == "user" }.text)
        }
        LocalCodingAgent.open(
            root, parent.resolve("no-read"), model, echo, effects = emptySet(), harnessDir = withSkills,
        ).use { agent ->
            assertFalse(agent.promptText().contains("<available_skills>"))
            assertTrue(agent.runtime.state.tools.none { it.name == "read" || it.name == "write" })
        }
        LocalCodingAgent.open(root, parent.resolve("read-only"), model, echo, harnessDir = withSkills).use { agent ->
            assertTrue(agent.runtime.state.tools.none { it.name == "write" || it.name == "bash" })
            assertContains(agent.promptText(), "<name>review</name>")
        }
    }

    @Test
    fun toolGuidelineEditsStayDynamicAndUnknownToolsAreNotRegistered() = workspace { root, home, parent ->
        val output = parent.resolve("tools-h0")
        exportExecutionHarness(HarnessExportRequest(root, output, effects = setOf(Effect.READ, Effect.WRITE)))
        Files.writeString(output.resolve("tools/read.md"), "Prefer the mounted read guideline.\n")
        Files.writeString(output.resolve("tools/edit.md"), "Keep edits tiny.\n")
        Files.writeString(output.resolve("tools/invented.md"), "Should never appear.\n")
        val descriptor = ToolDeclaration(
            "review_whitespace", "Return line numbers with trailing whitespace.",
            Json.parseToJsonElement("""{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}""").jsonObject,
        )
        LocalCodingAgent.open(
            root, home, model, echo, effects = setOf(Effect.READ), harnessDir = output,
            pluginGrants = listOf(PluginGrant("review", mapOf(descriptor.name to Effect.READ))),
        ).use { agent ->
            val before = agent.promptText("before")
            assertContains(before, "Prefer the mounted read guideline.")
            assertFalse(before.contains("Keep edits tiny."))
            assertFalse(before.contains("invented"))
            assertTrue(agent.runtime.state.tools.none { it.name == "edit" || it.name == "invented" })
            agent.runtime.reloadPlugins(listOf(HostPlugin("review", "1") {
                tool(AgentTool(descriptor) { _, _, _, _ -> ToolResult.text("ok") }, Effect.READ)
            }))
            val after = agent.promptText("after")
            assertContains(after, "review_whitespace")
            assertContains(after, "<tools>")
            assertContains(after, "- read:")
            assertContains(after, "Prefer the mounted read guideline.")
            assertTrue(agent.runtime.state.tools.any { it.name == descriptor.name })
            assertTrue(agent.runtime.state.tools.any { it.name == "read" })
            agent.runtime.reloadPlugins(emptyList())
            val removed = agent.promptText("removed")
            assertFalse(removed.contains("review_whitespace"))
            assertContains(removed, "<tools>")
            assertContains(removed, "- read:")
            assertTrue(agent.runtime.state.tools.any { it.name == "read" })
            assertTrue(agent.runtime.state.tools.none { it.name == descriptor.name })
        }
    }

    @Test
    fun invalidHarnessTreesAreRejected() = workspace { root, _, parent ->
        val output = parent.resolve("valid-h0")
        exportExecutionHarness(HarnessExportRequest(root, output))
        assertFailsWith<IllegalArgumentException> {
            exportExecutionHarness(HarnessExportRequest(root, output))
        }
        assertFailsWith<IllegalArgumentException> {
            exportExecutionHarness(HarnessExportRequest(root, root.resolve("inside")))
        }
        val hugeSkill = Files.createDirectories(root.resolve(".autodev3/skills/huge")).resolve("SKILL.md")
        Files.writeString(hugeSkill, "---\nname: huge\ndescription: Too big\n---\n" + "x".repeat(HARNESS_MAX_FILE_BYTES))
        assertFails {
            exportExecutionHarness(HarnessExportRequest(root, parent.resolve("huge-h0")))
        }
        Files.delete(hugeSkill)
        Files.delete(hugeSkill.parent)

        var copies = 0
        fun copyTree(): Path {
            val dest = parent.resolve("bad-${copies++}")
            output.toFile().copyRecursively(dest.toFile())
            return dest
        }

        val unknown = copyTree()
        Files.writeString(unknown.resolve("manifest.json"), """{"version":1,"mode":"default","skills":[],"extra":true}""")
        assertFails { loadExecutionHarness(unknown, root) }

        val missing = copyTree()
        Files.delete(missing.resolve("preamble.md"))
        assertFails { loadExecutionHarness(missing, root) }

        val version = copyTree()
        Files.writeString(version.resolve("manifest.json"), """{"version":"1","mode":"default","skills":[]}""")
        assertFails { loadExecutionHarness(version, root) }

        val runtime = copyTree()
        Files.writeString(runtime.resolve("manifest.json"), """{"version":1,"mode":"default","runtime":"/tmp/secret","skills":[]}""")
        assertFails { loadExecutionHarness(runtime, root) }

        val extra = copyTree()
        Files.writeString(extra.resolve("notes.md"), "nope")
        assertFails { loadExecutionHarness(extra, root) }

        val emptySkill = copyTree()
        Files.createDirectory(emptySkill.resolve("skills/unlisted"))
        assertFails { loadExecutionHarness(emptySkill, root) }

        val extraTools = copyTree()
        repeat(HARNESS_MAX_TOOLS + 1) { Files.createFile(extraTools.resolve("tools/unused-$it.md")) }
        assertFails { loadExecutionHarness(extraTools, root) }

        val binary = copyTree()
        Files.write(binary.resolve("memory.md"), byteArrayOf(0x00, 0x01))
        assertFails { loadExecutionHarness(binary, root) }

        val utf = copyTree()
        Files.write(utf.resolve("memory.md"), byteArrayOf(0xC3.toByte(), 0x28))
        assertFails { loadExecutionHarness(utf, root) }

        val huge = copyTree()
        Files.writeString(huge.resolve("memory.md"), "x".repeat(HARNESS_MAX_FILE_BYTES + 1))
        assertFails { loadExecutionHarness(huge, root) }

        if (java.io.File.separatorChar == '/') {
            val linked = copyTree()
            Files.delete(linked.resolve("memory.md"))
            Files.createSymbolicLink(linked.resolve("memory.md"), output.resolve("memory.md"))
            assertFails { loadExecutionHarness(linked, root) }
            val alias = parent.resolve("alias-h0")
            Files.createSymbolicLink(alias, output)
            assertFails { loadExecutionHarness(alias, root) }
        }

        val inside = root.resolve("mounted-h0")
        output.toFile().copyRecursively(inside.toFile())
        assertFails { loadExecutionHarness(inside, root) }
        loadExecutionHarness(output, root)
    }
}
