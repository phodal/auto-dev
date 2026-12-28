package cc.unitmesh.autodev.coding.resources

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class MemoryDisk(private val windows: Boolean = false) : ProjectContextFs {
    private val files = mutableMapOf<String, String>()
    private val dirs = mutableSetOf<String>()
    private val links = mutableMapOf<String, String>()
    private val originals = mutableMapOf<String, String>()
    val probed = mutableListOf<String>()

    init {
        rememberDir("/")
    }

    fun mkdir(path: String) {
        rememberDir(normalize(path))
    }

    fun write(path: String, content: String) {
        val normalized = normalize(path)
        rememberDir(parent(normalized))
        files[key(normalized)] = content
        originals[key(normalized)] = normalized
        links.remove(key(normalized))
    }

    fun symlink(target: String, path: String) {
        val normalized = normalize(path)
        rememberDir(parent(normalized))
        links[key(normalized)] = target
        originals[key(normalized)] = normalized
        files.remove(key(normalized))
    }

    override fun exists(path: String): Boolean {
        probed.add(path)
        return locate(path) != null
    }

    override fun read(path: String): String {
        val located = locate(path) ?: error("missing $path")
        return files[key(located)] ?: error("not a file $path")
    }

    override fun realpath(path: String): String = locate(path) ?: error("missing $path")

    override fun stat(path: String): ProjectContextStat? {
        val located = locate(path) ?: return null
        val locatedKey = key(located)
        return ProjectContextStat(locatedKey in files, locatedKey in dirs)
    }

    override fun lstat(path: String): ProjectContextStat? {
        val normalized = normalize(path)
        val stored = originals[key(normalized)] ?: return locate(path)?.let { stat(it) }
        val storedKey = key(stored)
        return when {
            storedKey in links -> ProjectContextStat(file = false, directory = false)
            storedKey in files -> ProjectContextStat(file = true, directory = false)
            storedKey in dirs -> ProjectContextStat(file = false, directory = true)
            else -> null
        }
    }

    private fun locate(path: String, depth: Int = 0): String? {
        if (depth > 32) return null
        val parts = normalize(path).trim('/').split('/').filter { it.isNotEmpty() }
        var current = ""
        for ((index, part) in parts.withIndex()) {
            current = if (current.isEmpty()) "/$part" else "$current/$part"
            val storedKey = key(current)
            val link = links[storedKey]
            if (link != null) {
                val rest = parts.drop(index + 1).joinToString("/")
                val target = if (link.startsWith("/")) link else join(parent(current), link)
                val combined = if (rest.isEmpty()) target else join(target, rest)
                return locate(combined, depth + 1)
            }
            if (index < parts.lastIndex && storedKey !in dirs) return null
        }
        val resolved = if (parts.isEmpty()) "/" else current
        val resolvedKey = key(resolved)
        return if (resolvedKey in files || resolvedKey in dirs) originals[resolvedKey] ?: resolved else null
    }

    private fun rememberDir(path: String) {
        var current = "/"
        dirs.add(key("/"))
        originals[key("/")] = "/"
        for (part in normalize(path).trim('/').split('/').filter { it.isNotEmpty() }) {
            current = if (current == "/") "/$part" else "$current/$part"
            dirs.add(key(current))
            originals.getOrPut(key(current)) { current }
        }
    }

    private fun key(path: String): String = if (windows) path.lowercase() else path
    private fun normalize(path: String): String = SlashProjectPaths().resolve(path)
    private fun parent(path: String): String = SlashProjectPaths().dirname(path)
    private fun join(base: String, name: String): String = SlashProjectPaths().join(base, name)
}

private fun diskLoader(disk: MemoryDisk, windows: Boolean = false) =
    ProjectContext(disk, SlashProjectPaths(windows = windows, cwd = "/"))

private fun MemoryDisk.linkWorktree(mainDir: String, worktreeDir: String, name: String) {
    val gitDir = "$mainDir/.git/worktrees/$name"
    mkdir(gitDir)
    write("$mainDir/.git/HEAD", "ref: refs/heads/main\n")
    write("$gitDir/HEAD", "ref: refs/heads/feat\n")
    write("$gitDir/commondir", "../..")
    mkdir(worktreeDir)
    write("$worktreeDir/.git", "gitdir: $gitDir\n")
}

class ProjectContextTest {
    @Test
    fun discoversAgentsMd() {
        val disk = MemoryDisk()
        disk.mkdir("/project")
        disk.mkdir("/agent")
        disk.write("/project/AGENTS.md", "# Project Guidelines\n\nBe helpful.")
        val files = diskLoader(disk).loadProjectContextFiles("/project", "/agent")
        assertTrue(files.any { it.path.contains("AGENTS.md") })
    }

    @Test
    fun prefersOverrideWhileKeepingAncestorLayers() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/project/service")
        disk.write("/agent/AGENTS.md", "global instructions")
        disk.write("/agent/AGENTS.override.md", "global override")
        disk.write("/project/AGENTS.md", "project instructions")
        disk.write("/project/service/AGENTS.md", "service instructions")
        disk.write("/project/service/AGENTS.override.md", "service override")
        val files = diskLoader(disk).loadProjectContextFiles("/project/service", "/agent")
        assertEquals(
            listOf(
                ProjectContextFile("/agent/AGENTS.override.md", "global override"),
                ProjectContextFile("/project/AGENTS.md", "project instructions"),
                ProjectContextFile("/project/service/AGENTS.override.md", "service override"),
            ),
            files,
        )
    }

    @Test
    fun ignoresDirectoryCandidatesAndFallsBackToClaude() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/project/AGENTS.override.md")
        disk.mkdir("/project/AGENTS.md")
        disk.write("/project/CLAUDE.md", "Fallback instructions")
        val files = diskLoader(disk).loadProjectContextFiles("/project", "/agent")
        assertEquals(listOf(ProjectContextFile("/project/CLAUDE.md", "Fallback instructions")), files)
    }

    @Test
    fun skipsDiscoveryWhenNoContextFiles() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/project")
        disk.write("/project/AGENTS.override.md", "override")
        disk.write("/project/AGENTS.md", "project")
        disk.write("/project/CLAUDE.md", "claude")
        val result = diskLoader(disk).loadPromptSources(
            PromptSourceOptions(cwd = "/project", agentDir = "/agent", noContextFiles = true),
        )
        assertEquals(emptyList(), result.agentsFiles)
    }

    @Test
    fun discoversProjectAndGlobalSystemPromptsWithSources() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/project/.pi")
        disk.write("/project/.pi/SYSTEM.md", "You are a helpful assistant.")
        val project = diskLoader(disk).loadPromptSources(PromptSourceOptions("/project", "/agent", projectTrusted = true))
        assertEquals("You are a helpful assistant.", project.systemPrompt)
        assertEquals(PromptPathSource("/project/.pi/SYSTEM.md"), project.systemPromptSource)

        disk.write("/agent/SYSTEM.md", "Global system prompt.")
        val stillProject = diskLoader(disk).loadPromptSources(PromptSourceOptions("/project", "/agent", projectTrusted = true))
        assertEquals("You are a helpful assistant.", stillProject.systemPrompt)

        val globalDisk = MemoryDisk()
        globalDisk.mkdir("/agent")
        globalDisk.mkdir("/project")
        globalDisk.write("/agent/SYSTEM.md", "Global system prompt.")
        val global = diskLoader(globalDisk).loadPromptSources(PromptSourceOptions("/project", "/agent", projectTrusted = true))
        assertEquals("Global system prompt.", global.systemPrompt)
        assertEquals(PromptPathSource("/agent/SYSTEM.md"), global.systemPromptSource)
    }

    @Test
    fun projectContextRequiresExplicitAccessAndReadOnlyAccessSkipsLinksAndGitIndirections() {
        val disk = MemoryDisk()
        disk.write("/agent/AGENTS.md", "Global")
        disk.write("/other/notes", "Outside")
        disk.symlink("/other/notes", "/project/AGENTS.md")
        disk.write("/project/CLAUDE.md", "Fallback")
        disk.write("/project/.git", "gitdir: /other")
        disk.write("/project/.pi/SYSTEM.md", "Untrusted")
        val options = PromptSourceOptions("/project", "/agent")
        val loader = diskLoader(disk)
        assertEquals(listOf("Global"), loader.loadPromptSources(options).agentsFiles.map { it.content })
        val readOnly = loader.loadPromptSources(options.copy(readProjectContext = true))
        assertEquals(listOf("Global", "Fallback"), readOnly.agentsFiles.map { it.content })
        assertNull(readOnly.systemPrompt)
        assertFalse(disk.probed.contains("/project/.git"))
        val trusted = loader.loadPromptSources(options.copy(projectTrusted = true, readProjectContext = true))
        assertEquals(listOf("Global", "Outside"), trusted.agentsFiles.map { it.content })
    }

    @Test
    fun untrustedProjectSkipsProjectPromptCandidatesButKeepsAgentsFiles() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/project/.pi")
        disk.write("/project/.pi/SYSTEM.md", "Project system prompt.")
        disk.write("/agent/SYSTEM.md", "Global system prompt.")
        disk.write("/agent/AGENTS.md", "Global instructions")
        disk.write("/project/AGENTS.md", "Project instructions")
        val result = diskLoader(disk).loadPromptSources(
            PromptSourceOptions("/project", "/agent", projectTrusted = false, readProjectContext = true),
        )
        assertEquals("Global system prompt.", result.systemPrompt)
        assertTrue(result.agentsFiles.any { it.path == "/agent/AGENTS.md" })
        assertTrue(result.agentsFiles.any { it.path == "/project/AGENTS.md" })
        assertFalse(disk.probed.contains("/project/.pi/SYSTEM.md"))
        assertFalse(disk.probed.contains("/project/.pi/APPEND_SYSTEM.md"))
    }

    @Test
    fun discoversAppendSystemPromptAndSources() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/project/.pi")
        disk.write("/project/.pi/APPEND_SYSTEM.md", "Additional instructions.")
        val result = diskLoader(disk).loadPromptSources(PromptSourceOptions("/project", "/agent", projectTrusted = true))
        assertTrue(result.appendSystemPrompt.contains("Additional instructions."))
        assertEquals(listOf(PromptPathSource("/project/.pi/APPEND_SYSTEM.md")), result.appendSystemPromptSources)
    }

    @Test
    fun literalAndFileBackedPromptOptions() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/project")
        disk.write("/custom-system.md", "Custom system prompt.")
        disk.write("/custom-append.md", "Custom append prompt.")
        val loader = diskLoader(disk)

        val literal = loader.loadPromptSources(
            PromptSourceOptions("/project", "/agent", systemPrompt = "Literal system prompt."),
        )
        assertEquals("Literal system prompt.", literal.systemPrompt)
        assertNull(literal.systemPromptSource)

        val fileBacked = loader.loadPromptSources(
            PromptSourceOptions("/project", "/agent", systemPrompt = "/custom-system.md"),
        )
        assertEquals("Custom system prompt.", fileBacked.systemPrompt)
        assertEquals(PromptPathSource("/custom-system.md"), fileBacked.systemPromptSource)

        val literalAppend = loader.loadPromptSources(
            PromptSourceOptions("/project", "/agent", appendSystemPrompt = listOf("Literal append prompt.")),
        )
        assertEquals(listOf("Literal append prompt."), literalAppend.appendSystemPrompt)
        assertEquals(emptyList(), literalAppend.appendSystemPromptSources)

        val mixedAppend = loader.loadPromptSources(
            PromptSourceOptions(
                "/project",
                "/agent",
                appendSystemPrompt = listOf("/custom-append.md", "Literal append prompt."),
            ),
        )
        assertEquals(listOf("Custom append prompt.", "Literal append prompt."), mixedAppend.appendSystemPrompt)
        assertEquals(listOf(PromptPathSource("/custom-append.md")), mixedAppend.appendSystemPromptSources)
    }

    @Test
    fun appliesPromptOverrides() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/project")
        val result = diskLoader(disk).loadPromptSources(
            PromptSourceOptions(
                cwd = "/project",
                agentDir = "/agent",
                agentsFilesOverride = { listOf(ProjectContextFile("/override.md", "override agents")) },
                systemPromptOverride = { "Custom system prompt" },
                appendSystemPromptOverride = { listOf("Custom append") },
            ),
        )
        assertEquals(listOf(ProjectContextFile("/override.md", "override agents")), result.agentsFiles)
        assertEquals("Custom system prompt", result.systemPrompt)
        assertEquals(listOf("Custom append"), result.appendSystemPrompt)
    }

    @Test
    fun stripsBomFromContextAndPromptFiles() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/project/.pi")
        disk.write("/project/AGENTS.md", "\uFEFFProject instructions")
        disk.write("/project/.pi/SYSTEM.md", "\uFEFFProject system prompt.")
        val files = diskLoader(disk).loadProjectContextFiles("/project", "/agent")
        assertEquals("Project instructions", files.single().content)
        val prompts = diskLoader(disk).loadPromptSources(PromptSourceOptions("/project", "/agent", projectTrusted = true))
        assertEquals("Project system prompt.", prompts.systemPrompt)
    }

    @Test
    fun loadsGlobalContextOnceWhenAgentDirSymlinksToAncestor() {
        val disk = MemoryDisk()
        disk.mkdir("/shared/project")
        disk.write("/shared/AGENTS.md", "shared instructions")
        disk.symlink("/shared", "/linked-agent")
        val files = diskLoader(disk).loadProjectContextFiles("/shared/project", "/linked-agent")
        assertEquals(listOf("/linked-agent/AGENTS.md"), files.map { it.path })
    }

    @Test
    fun loadsAncestorOnceWhenItSymlinksToGlobalFile() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/project")
        disk.write("/agent/AGENTS.md", "global instructions")
        disk.symlink("/agent/AGENTS.md", "/project/AGENTS.md")
        val files = diskLoader(disk).loadProjectContextFiles("/project", "/agent")
        assertEquals(listOf("/agent/AGENTS.md"), files.map { it.path })
    }

    @Test
    fun loadsGlobalOnceWhenAgentDirDiffersOnlyInCasing() {
        val disk = MemoryDisk(windows = true)
        disk.mkdir("/tmp/Demo/proj")
        disk.write("/tmp/Demo/AGENTS.md", "demo instructions")
        val files = diskLoader(disk, windows = true).loadProjectContextFiles("/tmp/Demo/proj", "/tmp/demo")
        assertEquals(listOf("demo instructions"), files.map { it.content })
    }

    @Test
    fun keepsDistinctFilesWithIdenticalContent() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/project")
        disk.write("/agent/AGENTS.md", "same instructions")
        disk.write("/project/AGENTS.md", "same instructions")
        val files = diskLoader(disk).loadProjectContextFiles("/project", "/agent")
        assertEquals(listOf("/agent/AGENTS.md", "/project/AGENTS.md"), files.map { it.path })
    }

    @Test
    fun skipsMainRepoDuplicateWhenWorktreeHasOwnContext() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/outer/main/worktrees/feat/src")
        disk.linkWorktree("/outer/main", "/outer/main/worktrees/feat", "feat")
        disk.write("/outer/main/AGENTS.md", "main repo instructions")
        disk.write("/outer/main/worktrees/feat/AGENTS.md", "worktree instructions")
        val files = diskLoader(disk).loadProjectContextFiles("/outer/main/worktrees/feat/src", "/agent")
        assertEquals(listOf("worktree instructions"), files.map { it.content })
    }

    @Test
    fun loadsWorktreeContextOnceWhenItSymlinksToMainFile() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/outer/main/worktrees/feat/src")
        disk.linkWorktree("/outer/main", "/outer/main/worktrees/feat", "feat")
        disk.write("/outer/main/AGENTS.md", "main repo instructions")
        disk.symlink("/outer/main/AGENTS.md", "/outer/main/worktrees/feat/AGENTS.md")
        val files = diskLoader(disk).loadProjectContextFiles("/outer/main/worktrees/feat/src", "/agent")
        assertEquals(listOf("/outer/main/worktrees/feat/AGENTS.md"), files.map { it.path })
    }

    @Test
    fun skipsMainDuplicateWhenMainFileIsAlsoASymlink() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/outer/main/worktrees/feat/src")
        disk.linkWorktree("/outer/main", "/outer/main/worktrees/feat", "feat")
        disk.write("/outer/shared-agents.md", "shared instructions")
        disk.symlink("/outer/shared-agents.md", "/outer/main/AGENTS.md")
        disk.symlink("/outer/shared-agents.md", "/outer/main/worktrees/feat/AGENTS.md")
        val files = diskLoader(disk).loadProjectContextFiles("/outer/main/worktrees/feat/src", "/agent")
        assertEquals(listOf("/outer/main/worktrees/feat/AGENTS.md"), files.map { it.path })
    }

    @Test
    fun inheritsMainContextWhenWorktreeRootHasNone() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/outer/main/worktrees/feat/src")
        disk.linkWorktree("/outer/main", "/outer/main/worktrees/feat", "feat")
        disk.write("/outer/main/AGENTS.md", "main repo instructions")
        val files = diskLoader(disk).loadProjectContextFiles("/outer/main/worktrees/feat/src", "/agent")
        assertEquals(listOf("main repo instructions"), files.map { it.content })
    }

    @Test
    fun skipsOnlyTheSameShadowedFilename() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/outer/main/worktrees/feat/src")
        disk.linkWorktree("/outer/main", "/outer/main/worktrees/feat", "feat")
        disk.write("/outer/main/CLAUDE.md", "main repo instructions")
        disk.write("/outer/main/worktrees/feat/AGENTS.md", "worktree instructions")
        val files = diskLoader(disk).loadProjectContextFiles("/outer/main/worktrees/feat/src", "/agent")
        assertEquals(listOf("main repo instructions", "worktree instructions"), files.map { it.content })
    }

    @Test
    fun keepsContainerContextInBareLayout() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/proj/.bare/worktrees/main")
        disk.mkdir("/proj/main")
        disk.write("/proj/.bare/HEAD", "ref: refs/heads/main\n")
        disk.write("/proj/.bare/worktrees/main/HEAD", "ref: refs/heads/main\n")
        disk.write("/proj/.bare/worktrees/main/commondir", "../..")
        disk.write("/proj/main/.git", "gitdir: /proj/.bare/worktrees/main\n")
        disk.write("/proj/AGENTS.md", "container instructions")
        disk.write("/proj/main/AGENTS.md", "worktree instructions")
        val files = diskLoader(disk).loadProjectContextFiles("/proj/main", "/agent")
        assertEquals(listOf("container instructions", "worktree instructions"), files.map { it.content })
    }

    @Test
    fun keepsAncestorsAboveMainRepo() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/outer/main/worktrees/feat/src")
        disk.linkWorktree("/outer/main", "/outer/main/worktrees/feat", "feat")
        disk.write("/outer/AGENTS.md", "outer instructions")
        disk.write("/outer/main/AGENTS.md", "main repo instructions")
        disk.write("/outer/main/worktrees/feat/AGENTS.md", "worktree instructions")
        val files = diskLoader(disk).loadProjectContextFiles("/outer/main/worktrees/feat/src", "/agent")
        assertEquals(listOf("outer instructions", "worktree instructions"), files.map { it.content })
    }

    @Test
    fun keepsSiblingWorktreeAndUnrelatedAncestors() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/outer/main")
        disk.mkdir("/outer/sib-feat/src")
        disk.linkWorktree("/outer/main", "/outer/sib-feat", "sib")
        disk.write("/outer/AGENTS.md", "outer instructions")
        disk.write("/outer/sib-feat/AGENTS.md", "sibling worktree instructions")
        val files = diskLoader(disk).loadProjectContextFiles("/outer/sib-feat/src", "/agent")
        assertEquals(listOf("outer instructions", "sibling worktree instructions"), files.map { it.content })
    }

    @Test
    fun keepsSuperprojectContextInsideSubmodule() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/super/vendor/lib/src")
        disk.mkdir("/super/.git/modules/vendor/lib")
        disk.write("/super/AGENTS.md", "superproject instructions")
        disk.write("/super/vendor/lib/AGENTS.md", "submodule instructions")
        disk.write("/super/.git/modules/vendor/lib/HEAD", "ref: refs/heads/main\n")
        disk.write("/super/vendor/lib/.git", "gitdir: /super/.git/modules/vendor/lib\n")
        val files = diskLoader(disk).loadProjectContextFiles("/super/vendor/lib/src", "/agent")
        assertEquals(listOf("superproject instructions", "submodule instructions"), files.map { it.content })
    }

    @Test
    fun climbsPastOrdinaryRepoRoot() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/outer/repo/src")
        disk.mkdir("/outer/repo/.git")
        disk.write("/outer/repo/.git/HEAD", "ref: refs/heads/main\n")
        disk.write("/outer/AGENTS.md", "outer instructions")
        disk.write("/outer/repo/AGENTS.md", "repo instructions")
        disk.write("/outer/repo/src/AGENTS.md", "leaf instructions")
        val files = diskLoader(disk).loadProjectContextFiles("/outer/repo/src", "/agent")
        assertEquals(listOf("outer instructions", "repo instructions", "leaf instructions"), files.map { it.content })
    }

    @Test
    fun climbsNormallyWhenGitdirTargetIsMissing() {
        val disk = MemoryDisk()
        disk.mkdir("/agent")
        disk.mkdir("/corrupt/src")
        disk.write("/corrupt/.git", "gitdir: /nonexistent/path/worktrees/feat\n")
        disk.write("/corrupt/AGENTS.md", "repo instructions")
        disk.write("/corrupt/src/AGENTS.md", "src instructions")
        val files = diskLoader(disk).loadProjectContextFiles("/corrupt/src", "/agent")
        assertEquals(listOf("repo instructions", "src instructions"), files.map { it.content })
    }
}
