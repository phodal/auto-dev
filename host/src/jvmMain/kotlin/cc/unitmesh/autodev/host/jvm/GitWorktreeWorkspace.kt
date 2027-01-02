package cc.unitmesh.autodev.host.jvm

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

@Serializable
data class WorkspaceMarker(
    val sessionId: String,
    val branch: String,
    val repo: String,
    val createdBy: String = "autodev4",
)

data class WorkspaceStatus(
    val sessionId: String,
    val path: Path,
    val branch: String,
    val dirty: Boolean,
    val porcelain: String,
)

class WorkspaceConflict(message: String) : IllegalStateException(message)

/**
 * First-class per-session git worktree. Only worktrees created by this manager
 * may be entered, switched, or destroyed. Ownership markers stay outside the tree
 * so they do not make a clean checkout look dirty.
 */
class GitWorktreeWorkspace(
    private val repo: Path,
    private val root: Path,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val source = repo.toRealPath()

    init {
        require(Files.isDirectory(source)) { "Repository does not exist" }
        git(source, "rev-parse", "--is-inside-work-tree")
        Files.createDirectories(root)
        Files.createDirectories(ownersDir())
    }

    fun create(sessionId: String, branch: String = "autodev/$sessionId"): WorkspaceStatus {
        require(sessionId.isNotBlank()) { "sessionId is required" }
        val path = worktreePath(sessionId)
        if (Files.exists(path)) {
            val marker = readMarker(sessionId) ?: throw WorkspaceConflict("Refusing to reuse a worktree this platform did not create")
            require(marker.sessionId == sessionId) { "Worktree belongs to another session" }
            return status(sessionId)
        }
        git(source, "worktree", "add", "-b", branch, path.toString())
        writeMarker(WorkspaceMarker(sessionId, branch, source.toString()))
        return status(sessionId)
    }

    fun status(sessionId: String): WorkspaceStatus {
        val path = ownedPath(sessionId)
        val marker = readMarker(sessionId)!!
        val porcelain = git(path, "status", "--porcelain")
        return WorkspaceStatus(sessionId, path, marker.branch, porcelain.isNotBlank(), porcelain)
    }

    fun dirty(sessionId: String): Boolean = status(sessionId).dirty

    /** Entering a dirty worktree requires an explicit acknowledgement. */
    fun enter(sessionId: String, acknowledgeDirty: Boolean = false): WorkspaceStatus {
        val current = status(sessionId)
        if (current.dirty && !acknowledgeDirty) {
            throw WorkspaceConflict("工作区有未提交改动，进入前需要确认暂停或显式 acknowledge_dirty")
        }
        return current
    }

    fun destroy(sessionId: String, force: Boolean = false) {
        val path = ownedPath(sessionId)
        val marker = readMarker(sessionId)!!
        if (dirty(sessionId) && !force) {
            throw WorkspaceConflict("工作区有未提交改动，默认拒绝销毁；需要显式 force")
        }
        git(source, "worktree", "remove", "--force", path.toString())
        runCatching { git(source, "branch", "-D", marker.branch) }
        Files.deleteIfExists(markerFile(sessionId))
        check(Files.notExists(path)) { "Worktree path still exists after removal" }
    }

    fun switch(fromSession: String, toSession: String, acknowledgeDirty: Boolean = false): WorkspaceStatus {
        val current = status(fromSession)
        if (current.dirty && !acknowledgeDirty) {
            throw WorkspaceConflict("当前工作区有未提交改动，切换前需要确认暂停")
        }
        return enter(toSession, acknowledgeDirty)
    }

    private fun worktreePath(sessionId: String): Path = root.resolve(sessionId).toAbsolutePath().normalize()

    private fun ownersDir(): Path = root.resolve(".owners")

    private fun ownedPath(sessionId: String): Path {
        val path = worktreePath(sessionId)
        if (!Files.isDirectory(path)) throw WorkspaceConflict("Workspace $sessionId does not exist")
        val marker = readMarker(sessionId) ?: throw WorkspaceConflict("Refusing to touch a worktree this platform did not create")
        if (marker.createdBy != "autodev4" || marker.sessionId != sessionId) {
            throw WorkspaceConflict("Refusing to touch a worktree this platform did not create")
        }
        return path
    }

    private fun markerFile(sessionId: String) = ownersDir().resolve("$sessionId.json")

    private fun writeMarker(marker: WorkspaceMarker) {
        Files.writeString(markerFile(marker.sessionId), json.encodeToString(WorkspaceMarker.serializer(), marker))
    }

    private fun readMarker(sessionId: String): WorkspaceMarker? {
        val file = markerFile(sessionId)
        if (!Files.isRegularFile(file)) return null
        return json.decodeFromString(WorkspaceMarker.serializer(), Files.readString(file))
    }

    private fun git(cwd: Path, vararg args: String): String {
        val process = ProcessBuilder(listOf("git", "-C", cwd.toString()) + args)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("git ${args.joinToString(" ")} timed out")
        }
        if (process.exitValue() != 0) error(output.ifBlank { "git ${args.joinToString(" ")} failed" })
        return output.trim()
    }
}
