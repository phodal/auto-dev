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
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProjectContextHostTest {
    private val model = Model("fixture", "local", "test")
    private val echo = ModelStream { request, _ ->
        val user = request.messages.last { it.role == "user" }
        Message.assistant(model, listOf(textBlock(user.text)))
    }

    private fun workspace(test: suspend (root: Path, home: Path, parent: Path) -> Unit) = runTest {
        val dir = Files.createTempDirectory("autodev3-context-").toRealPath()
        try {
            test(Files.createDirectory(dir.resolve("repo")), dir.resolve("sessions"), dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private suspend fun LocalCodingAgent.promptText(): String {
        prompt("hello")
        return runtime.state.systemPrompt
    }

    @Test
    fun defaultOpenKeepsProjectFilesOutOfThePrompt() = workspace { root, home, parent ->
        Files.writeString(root.resolve("AGENTS.md"), "workspace-agents-token")
        Files.createDirectories(root.resolve(".autodev3"))
        Files.writeString(root.resolve(".autodev3/SYSTEM.md"), "workspace-system-token")
        Files.writeString(parent.resolve("AGENTS.md"), "parent-agents-token")
        LocalCodingAgent.open(root, home, model, echo).use { agent ->
            val prompt = agent.promptText()
            assertFalse(prompt.contains("workspace-agents-token"))
            assertFalse(prompt.contains("workspace-system-token"))
            assertFalse(prompt.contains("parent-agents-token"))
            assertContains(prompt, "You are AutoDev")
        }
    }

    @Test
    fun enabledContextProjectsAgentsSystemAndAppend() = workspace { root, home, _ ->
        Files.writeString(root.resolve("AGENTS.md"), "project instructions")
        Files.writeString(root.resolve("CLAUDE.md"), "claude fallback")
        val config = Files.createDirectories(root.resolve(".autodev3"))
        Files.writeString(config.resolve("SYSTEM.md"), "You are a helpful assistant.")
        Files.writeString(config.resolve("APPEND_SYSTEM.md"), "Additional instructions.")
        LocalCodingAgent.open(root, home, model, echo, loadProjectContext = true).use { agent ->
            val prompt = agent.promptText()
            assertContains(prompt, "You are a helpful assistant.")
            assertFalse(prompt.contains("You are AutoDev"))
            assertContains(prompt, "Additional instructions.")
            assertContains(prompt, "<project_instructions path=\"${root.resolve("AGENTS.md")}\">")
            assertContains(prompt, "project instructions")
            assertFalse(prompt.contains("claude fallback"))
        }
    }

    @Test
    fun overrideWinsAndExplicitSystemPromptStaysAheadOfDiscoveredSystem() = workspace { root, home, _ ->
        Files.writeString(root.resolve("AGENTS.md"), "project instructions")
        Files.writeString(root.resolve("AGENTS.override.md"), "override instructions")
        Files.createDirectories(root.resolve(".autodev3"))
        Files.writeString(root.resolve(".autodev3/SYSTEM.md"), "discovered system")
        LocalCodingAgent.open(
            root, home, model, echo, systemPrompt = "Literal system prompt.", loadProjectContext = true,
        ).use { agent ->
            val prompt = agent.promptText()
            assertContains(prompt, "Literal system prompt.")
            assertFalse(prompt.contains("discovered system"))
            assertContains(prompt, "override instructions")
            assertFalse(prompt.contains("project instructions"))
        }
    }

    @Test
    fun resourcesFlagAndReadEffectAreBothRequired() = workspace { root, home, _ ->
        Files.writeString(root.resolve("AGENTS.md"), "gated-agents-token")
        Files.createDirectories(root.resolve(".autodev3"))
        Files.writeString(root.resolve(".autodev3/SYSTEM.md"), "gated-system-token")
        for ((resources, effects) in listOf(false to setOf(Effect.READ), true to emptySet())) {
            LocalCodingAgent.open(
                root, home, model, echo,
                effects = effects, loadProjectResources = resources, loadProjectContext = true,
            ).use { agent ->
                val prompt = agent.promptText()
                assertFalse(prompt.contains("gated-agents-token"))
                assertFalse(prompt.contains("gated-system-token"))
            }
        }
    }

    @Test
    fun parentHomeSymlinkSecretsAndOversizedFilesStayOut() = workspace { root, home, parent ->
        Files.writeString(parent.resolve("AGENTS.md"), "parent-agents-token")
        Files.writeString(parent.resolve("SYSTEM.md"), "parent-system-token")
        Files.createDirectories(parent.resolve(".autodev3-agent"))
        Files.writeString(parent.resolve(".autodev3-agent/AGENTS.md"), "user-agent-token")
        Files.writeString(parent.resolve(".autodev3-agent/SYSTEM.md"), "user-system-token")
        Files.writeString(root.resolve(".env"), "secret-env-token")
        Files.writeString(root.resolve("CLAUDE.md"), "safe claude")
        Files.writeString(root.resolve("HUGE.md"), "x".repeat(PROJECT_CONTEXT_MAX_BYTES + 1))
        Files.writeString(root.resolve("AGENTS.md"), "x".repeat(PROJECT_CONTEXT_MAX_BYTES + 1))
        val script = root.resolve("setup.sh")
        Files.writeString(script, "#!/bin/sh\necho ran > '${root.resolve("script-ran")}'\n")
        script.toFile().setExecutable(true)
        if (FileSeparator.isUnix) {
            Files.createSymbolicLink(root.resolve("linked.md"), parent.resolve("AGENTS.md"))
            Files.deleteIfExists(root.resolve("AGENTS.md"))
            Files.createSymbolicLink(root.resolve("AGENTS.md"), parent.resolve("AGENTS.md"))
        }
        LocalCodingAgent.open(root, home, model, echo, loadProjectContext = true).use { agent ->
            val prompt = agent.promptText()
            assertFalse(prompt.contains("parent-agents-token"))
            assertFalse(prompt.contains("parent-system-token"))
            assertFalse(prompt.contains("user-agent-token"))
            assertFalse(prompt.contains("user-system-token"))
            assertFalse(prompt.contains("secret-env-token"))
            assertContains(prompt, "safe claude")
            assertFalse(Files.exists(root.resolve("script-ran")))
        }
    }

    @Test
    fun gitIndirectionCannotReadOutsideTheWorkspace() = workspace { root, home, parent ->
        val outside = Files.createDirectories(parent.resolve("outside-git"))
        Files.writeString(outside.resolve("HEAD"), "ref: refs/heads/main\n")
        Files.writeString(outside.resolve("secret"), "git-outside-token")
        Files.writeString(parent.resolve("AGENTS.md"), "main-outside-token")
        Files.writeString(root.resolve(".git"), "gitdir: $outside\n")
        Files.writeString(root.resolve(".env"), "secret-env-token")
        Files.writeString(root.resolve("AGENTS.md"), "worktree instructions")
        LocalCodingAgent.open(root, home, model, echo, loadProjectContext = true).use { agent ->
            val prompt = agent.promptText()
            assertContains(prompt, "worktree instructions")
            assertFalse(prompt.contains("git-outside-token"))
            assertFalse(prompt.contains("main-outside-token"))
        }
        val fs = JvmProjectContextFs(root)
        assertFalse(fs.exists(outside.resolve("HEAD").toString()))
        assertFalse(fs.exists(parent.resolve("AGENTS.md").toString()))
        assertFails { fs.read(outside.resolve("secret").toString()) }
        assertFails { fs.read(root.resolve(".env").toString()) }
    }

    @Test
    fun adapterReadsWorkspaceFilesAndRejectsTraversal() = workspace { root, _, parent ->
        Files.writeString(root.resolve("AGENTS.md"), "\uFEFFinside")
        Files.writeString(parent.resolve("outside.md"), "outside")
        Files.writeString(root.resolve("HUGE.md"), "x".repeat(PROJECT_CONTEXT_MAX_BYTES + 1))
        val fs = JvmProjectContextFs(root)
        val paths = JvmProjectContextPaths(root)
        assertTrue(fs.exists(root.resolve("AGENTS.md").toString()))
        assertEquals("\uFEFFinside", fs.read(root.resolve("AGENTS.md").toString()))
        assertEquals(root.resolve("AGENTS.md").toString(), fs.realpath(root.resolve("AGENTS.md").toString()))
        assertEquals(true, fs.stat(root.resolve("AGENTS.md").toString())?.file)
        assertFalse(fs.exists(root.resolve("HUGE.md").toString()))
        assertFalse(fs.exists(paths.resolve(root.toString(), "../outside.md")))
        assertFails { fs.read(parent.resolve("outside.md").toString()) }
        val sources = loadWorkspacePromptSources(root)
        assertEquals(listOf("inside"), sources.agentsFiles.map { it.content })
    }
}

private object FileSeparator {
    val isUnix: Boolean get() = java.io.File.separatorChar == '/'
}
