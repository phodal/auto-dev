package cc.unitmesh.autodev.coding.resources

import kotlin.coroutines.cancellation.CancellationException

data class ProjectContextFile(val path: String, val content: String)

data class PromptPathSource(val path: String)

data class PromptSources(
    val agentsFiles: List<ProjectContextFile>,
    val systemPrompt: String?,
    val systemPromptSource: PromptPathSource?,
    val appendSystemPrompt: List<String>,
    val appendSystemPromptSources: List<PromptPathSource>,
)

data class ProjectContextStat(val file: Boolean, val directory: Boolean)

/** Injected filesystem. Hosts own encoding, access checks, and symlink policy. */
interface ProjectContextFs {
    fun exists(path: String): Boolean
    fun read(path: String): String
    fun realpath(path: String): String
    fun stat(path: String): ProjectContextStat?
    fun lstat(path: String): ProjectContextStat? = stat(path)
}

/** Injected path dialect. Comparison uses resolve, not realpath. */
interface ProjectContextPaths {
    val separator: Char
    val windows: Boolean
    fun isAbsolute(path: String): Boolean
    fun join(base: String, name: String): String
    fun dirname(path: String): String
    fun basename(path: String): String
    fun resolve(path: String): String
    fun resolve(base: String, path: String): String
}

/** POSIX placement for hosts that already use slash paths. */
class SlashProjectPaths(
    override val windows: Boolean = false,
    private val cwd: String = "/",
) : ProjectContextPaths {
    override val separator: Char = '/'
    override fun isAbsolute(path: String): Boolean = path.startsWith('/')
    override fun join(base: String, name: String): String = normalize(concat(base, name), keepSlash = true)
    override fun dirname(path: String): String {
        val normalized = resolve(path)
        if (normalized == "/") return "/"
        val trimmed = normalized.trimEnd('/')
        val index = trimmed.lastIndexOf('/')
        return if (index <= 0) "/" else trimmed.substring(0, index)
    }
    override fun basename(path: String): String {
        val trimmed = path.trimEnd('/')
        if (trimmed.isEmpty() || trimmed == "/") return trimmed.ifEmpty { path }
        return trimmed.substringAfterLast('/')
    }
    override fun resolve(path: String): String = resolve(cwd, path)
    override fun resolve(base: String, path: String): String {
        if (isAbsolute(path)) return normalize(path)
        return normalize(concat(if (isAbsolute(base)) base else resolve(base), path))
    }

    private fun concat(base: String, path: String): String = when {
        base.isEmpty() -> path
        path.isEmpty() -> base
        base.endsWith('/') -> base + path
        else -> "$base/$path"
    }

    private fun normalize(path: String, keepSlash: Boolean = false): String {
        val absolute = isAbsolute(path)
        val segments = mutableListOf<String>()
        for (segment in path.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> when {
                    segments.isNotEmpty() && segments.last() != ".." -> segments.removeAt(segments.lastIndex)
                    !absolute -> segments.add(segment)
                }
                else -> segments.add(segment)
            }
        }
        val normalized = ((if (absolute) "/" else "") + segments.joinToString("/")).ifEmpty { "." }
        return if (keepSlash && path.endsWith('/') && !normalized.endsWith('/')) "$normalized/" else normalized
    }
}

data class PromptSourceOptions(
    val cwd: String,
    val agentDir: String?,
    val projectTrusted: Boolean = false,
    val readProjectContext: Boolean = projectTrusted,
    val noContextFiles: Boolean = false,
    val systemPrompt: String? = null,
    val appendSystemPrompt: List<String>? = null,
    val agentsFilesOverride: ((List<ProjectContextFile>) -> List<ProjectContextFile>)? = null,
    val systemPromptOverride: ((String?) -> String?)? = null,
    val appendSystemPromptOverride: ((List<String>) -> List<String>)? = null,
)

/**
 * Discovers AGENTS/CLAUDE context files and SYSTEM/APPEND_SYSTEM prompts.
 * File access is fully injected; this type never reads process state.
 */
class ProjectContext(
    private val fs: ProjectContextFs,
    private val paths: ProjectContextPaths,
    private val configDirName: String = ".pi",
) {
    fun loadProjectContextFiles(
        cwd: String, agentDir: String?, followProjectLinks: Boolean = true,
    ): List<ProjectContextFile> {
        val resolvedCwd = paths.resolve(cwd)
        val resolvedAgentDir = agentDir?.let(paths::resolve)
        val contextFiles = mutableListOf<ProjectContextFile>()
        val seenPathKeys = mutableSetOf<String>()

        resolvedAgentDir?.let { loadContextFileFromDir(it) }?.let { global ->
            contextFiles.add(global)
            seenPathKeys.add(resourcePathKey(global.path))
        }

        val ancestorContextFiles = mutableListOf<ProjectContextFile>()
        // Reading a Git indirection file can lead outside the authorized context directories.
        val shadowedContextFile = if (followProjectLinks) findShadowedContextFile(resolvedCwd) else null
        var currentDir = resolvedCwd
        while (true) {
            val contextFile = loadContextFileFromDir(currentDir, followProjectLinks)
            val isShadowed = shadowedContextFile != null &&
                contextFile != null &&
                pathsEqual(paths.join(canonicalize(currentDir), paths.basename(contextFile.path)), shadowedContextFile)
            if (contextFile != null && !isShadowed) {
                val pathKey = resourcePathKey(contextFile.path)
                if (pathKey !in seenPathKeys) {
                    ancestorContextFiles.add(0, contextFile)
                    seenPathKeys.add(pathKey)
                }
            }
            val parentDir = paths.dirname(currentDir)
            if (parentDir == currentDir) break
            currentDir = parentDir
        }
        contextFiles.addAll(ancestorContextFiles)
        return contextFiles
    }

    fun loadPromptSources(options: PromptSourceOptions): PromptSources {
        val cwd = paths.resolve(options.cwd)
        val agentDir = options.agentDir?.let(paths::resolve)
        val loadedAgents = when {
            options.noContextFiles -> emptyList()
            !options.readProjectContext -> listOfNotNull(agentDir?.let { loadContextFileFromDir(it) })
            else -> loadProjectContextFiles(cwd, agentDir, options.projectTrusted)
        }
        val agentsFiles = options.agentsFilesOverride?.invoke(loadedAgents) ?: loadedAgents

        val systemPromptSource = options.systemPrompt ?: discoverSystemPromptFile(cwd, agentDir, options.projectTrusted)
        val baseSystemPrompt = resolvePromptInput(systemPromptSource, cwd)
        val systemOverride = options.systemPromptOverride
        val systemPrompt = if (systemOverride != null) systemOverride(baseSystemPrompt) else baseSystemPrompt
        val systemPromptSourcePath = existingResolved(systemPromptSource, cwd)

        val appendSources = options.appendSystemPrompt ?: listOfNotNull(
            discoverAppendSystemPromptFile(cwd, agentDir, options.projectTrusted),
        )
        val baseAppend = appendSources.mapNotNull { resolvePromptInput(it, cwd) }
        val appendSystemPrompt = options.appendSystemPromptOverride?.invoke(baseAppend) ?: baseAppend
        val appendSystemPromptSources = appendSources.mapNotNull { existingResolved(it, cwd) }.map(::PromptPathSource)

        return PromptSources(
            agentsFiles = agentsFiles,
            systemPrompt = systemPrompt,
            systemPromptSource = systemPromptSourcePath?.let(::PromptPathSource),
            appendSystemPrompt = appendSystemPrompt,
            appendSystemPromptSources = appendSystemPromptSources,
        )
    }

    private fun discoverSystemPromptFile(cwd: String, agentDir: String?, projectTrusted: Boolean): String? {
        if (projectTrusted) {
            val projectPath = paths.join(paths.join(cwd, configDirName), "SYSTEM.md")
            if (fs.exists(projectPath)) return projectPath
        }
        val globalPath = paths.join(agentDir ?: return null, "SYSTEM.md")
        return if (fs.exists(globalPath)) globalPath else null
    }

    private fun discoverAppendSystemPromptFile(cwd: String, agentDir: String?, projectTrusted: Boolean): String? {
        if (projectTrusted) {
            val projectPath = paths.join(paths.join(cwd, configDirName), "APPEND_SYSTEM.md")
            if (fs.exists(projectPath)) return projectPath
        }
        val globalPath = paths.join(agentDir ?: return null, "APPEND_SYSTEM.md")
        return if (fs.exists(globalPath)) globalPath else null
    }

    private fun resolvePromptInput(input: String?, cwd: String): String? {
        if (input.isNullOrEmpty()) return null
        val candidate = promptCandidate(input, cwd)
        if (fs.exists(candidate)) {
            return attempt({ input }) { stripBom(fs.read(candidate)) }
        }
        return input
    }

    private fun existingResolved(input: String?, cwd: String): String? {
        if (input.isNullOrEmpty()) return null
        val candidate = promptCandidate(input, cwd)
        return if (fs.exists(candidate)) paths.resolve(candidate) else null
    }

    private fun promptCandidate(input: String, cwd: String): String =
        if (paths.isAbsolute(input)) input else paths.resolve(cwd, input)

    private fun loadContextFileFromDir(dir: String, followLinks: Boolean = true): ProjectContextFile? {
        for (filename in CONTEXT_CANDIDATES) {
            val filePath = paths.join(dir, filename)
            val loaded = attempt({ null as ProjectContextFile? }) {
                val stat = if (followLinks) fs.stat(filePath) else fs.lstat(filePath)
                if (stat?.file != true) return@attempt null
                ProjectContextFile(filePath, stripBom(fs.read(filePath)))
            }
            if (loaded != null) return loaded
        }
        return null
    }

    private fun findShadowedContextFile(cwd: String): String? {
        val gitPaths = findGitPaths(cwd) ?: return null
        val commonGitDir = canonicalize(gitPaths.commonGitDir)
        val worktreeRoot = canonicalize(gitPaths.repoDir)
        val mainRepoRoot = paths.dirname(commonGitDir)
        if (!isPathWithin(mainRepoRoot, worktreeRoot) || pathsEqual(worktreeRoot, mainRepoRoot)) return null
        if (!pathsEqual(canonicalize(paths.join(mainRepoRoot, ".git")), commonGitDir)) return null
        val worktreeContextFile = loadContextFileFromDir(worktreeRoot) ?: return null
        return paths.join(mainRepoRoot, paths.basename(worktreeContextFile.path))
    }

    private fun findGitPaths(cwd: String): GitPaths? {
        var dir = cwd
        while (true) {
            val gitPath = paths.join(dir, ".git")
            if (fs.exists(gitPath)) {
                val found = try {
                    val stat = fs.stat(gitPath)
                    when {
                        stat == null -> GitLookup.Stop
                        stat.file -> {
                            val content = fs.read(gitPath).trim()
                            if (!content.startsWith("gitdir: ")) {
                                null
                            } else {
                                val gitDir = paths.resolve(dir, content.substring(8).trim())
                                val headPath = paths.join(gitDir, "HEAD")
                                if (!fs.exists(headPath)) {
                                    GitLookup.Stop
                                } else {
                                    val commonDirPath = paths.join(gitDir, "commondir")
                                    val commonGitDir = if (fs.exists(commonDirPath)) {
                                        paths.resolve(gitDir, fs.read(commonDirPath).trim())
                                    } else {
                                        gitDir
                                    }
                                    GitPaths(dir, commonGitDir, headPath)
                                }
                            }
                        }
                        stat.directory -> {
                            val headPath = paths.join(gitPath, "HEAD")
                            if (!fs.exists(headPath)) GitLookup.Stop else GitPaths(dir, gitPath, headPath)
                        }
                        else -> null
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return null
                }
                when (found) {
                    GitLookup.Stop -> return null
                    is GitPaths -> return found
                }
            }
            val parent = paths.dirname(dir)
            if (parent == dir) return null
            dir = parent
        }
    }

    private fun resourcePathKey(path: String): String = comparisonKey(canonicalize(path))

    private fun canonicalize(path: String): String = try {
        fs.realpath(path)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        path
    }

    private fun comparisonKey(path: String): String {
        val resolved = paths.resolve(path)
        return if (paths.windows) resolved.lowercase() else resolved
    }

    private fun pathsEqual(left: String, right: String): Boolean = comparisonKey(left) == comparisonKey(right)

    private fun isPathWithin(parent: String, child: String): Boolean {
        val parentKey = comparisonKey(parent)
        val childKey = comparisonKey(child)
        if (childKey == parentKey) return true
        val prefix = if (parentKey.endsWith(paths.separator)) parentKey else parentKey + paths.separator
        return childKey.startsWith(prefix)
    }

    private fun stripBom(content: String): String = content.removePrefix("\uFEFF")

    private data class GitPaths(val repoDir: String, val commonGitDir: String, val headPath: String)

    private object GitLookup {
        val Stop = GitPaths("", "", "")
    }

    companion object {
        private val CONTEXT_CANDIDATES = listOf(
            "AGENTS.override.md", "AGENTS.md", "AGENTS.MD", "CLAUDE.md", "CLAUDE.MD",
        )
    }
}
