package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.coding.resources.ProjectContext
import cc.unitmesh.autodev.coding.resources.ProjectContextFs
import cc.unitmesh.autodev.coding.resources.ProjectContextPaths
import cc.unitmesh.autodev.coding.resources.ProjectContextStat
import cc.unitmesh.autodev.coding.resources.PromptSourceOptions
import cc.unitmesh.autodev.coding.resources.PromptSources
import java.io.File
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal const val PROJECT_CONTEXT_MAX_BYTES = 1024 * 1024

/** Path dialect for the local JVM host. Authorization stays in the filesystem adapter. */
internal class JvmProjectContextPaths(cwd: Path) : ProjectContextPaths {
    private val cwd = cwd.toAbsolutePath().normalize()
    override val separator: Char = File.separatorChar
    override val windows: Boolean = separator == '\\'

    override fun isAbsolute(path: String): Boolean = parse(path)?.isAbsolute == true

    override fun join(base: String, name: String): String =
        parse(base)?.resolve(name)?.toString() ?: "$base$separator$name"

    override fun dirname(path: String): String {
        val parsed = parse(path) ?: return path
        return parsed.parent?.toString() ?: parsed.toString()
    }

    override fun basename(path: String): String = parse(path)?.fileName?.toString() ?: path

    override fun resolve(path: String): String = resolve(cwd.toString(), path)

    override fun resolve(base: String, path: String): String {
        val root = parse(base) ?: cwd
        val parsed = parse(path) ?: return path
        val combined = if (parsed.isAbsolute) parsed else root.resolve(parsed)
        return combined.normalize().toAbsolutePath().toString()
    }

    private fun parse(path: String): Path? = try {
        Path.of(path)
    } catch (_: InvalidPathException) {
        null
    }
}

/**
 * Workspace-scoped NIO adapter. Rejects parents, user paths, symlinks, secrets, and oversized files.
 * Missing or denied entries look absent so shared discovery can continue.
 */
internal class JvmProjectContextFs(
    root: Path,
    private val maxBytes: Int = PROJECT_CONTEXT_MAX_BYTES,
) : ProjectContextFs {
    private val workspace = JvmWorkspace(root, JvmWorkspace.Access.FILE)

    init {
        require(maxBytes in 1 until Int.MAX_VALUE)
    }

    override fun exists(path: String): Boolean = stat(path) != null

    override fun read(path: String): String {
        val target = locate(path)?.takeIf(::isReadableFile) ?: error("Project context path is not readable")
        val data = Files.newInputStream(target, NOFOLLOW_LINKS).use { it.readNBytes(maxBytes + 1) }
        require(data.size <= maxBytes) { "Project context file exceeds the configured $maxBytes byte limit" }
        require(0.toByte() !in data) { "Binary project context files cannot be read as text" }
        return data.decodeToString(throwOnInvalidSequence = true)
    }

    override fun realpath(path: String): String {
        val target = locate(path) ?: error("Project context path is missing")
        return target.toRealPath(NOFOLLOW_LINKS).toString()
    }

    override fun stat(path: String): ProjectContextStat? {
        val target = locate(path) ?: return null
        return try {
            when {
                isReadableFile(target) -> ProjectContextStat(file = true, directory = false)
                Files.isDirectory(target, NOFOLLOW_LINKS) -> ProjectContextStat(file = false, directory = true)
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    override fun lstat(path: String): ProjectContextStat? = stat(path)

    private fun locate(path: String): Path? = try {
        require(workspace.real.toRealPath() == workspace.real) { "Workspace root changed" }
        val target = workspace.resolve(path)
        if (Files.notExists(target, NOFOLLOW_LINKS)) null else target
    } catch (_: Exception) {
        null
    }

    private fun isReadableFile(target: Path): Boolean =
        Files.isRegularFile(target, NOFOLLOW_LINKS) && Files.size(target) in 0..maxBytes.toLong()
}

/** Load workspace AGENTS/CLAUDE and .autodev3 SYSTEM/APPEND files through the shared kernel. */
internal fun loadWorkspacePromptSources(root: Path): PromptSources {
    val paths = JvmProjectContextPaths(root)
    return ProjectContext(JvmProjectContextFs(root), paths, ".autodev3").loadPromptSources(
        PromptSourceOptions(
            cwd = root.toString(),
            agentDir = null,
            projectTrusted = true,
            readProjectContext = true,
        ),
    )
}
