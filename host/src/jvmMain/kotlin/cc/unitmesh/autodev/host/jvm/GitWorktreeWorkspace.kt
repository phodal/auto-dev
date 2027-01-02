package cc.unitmesh.autodev.host.jvm

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@Serializable
data class WorkspaceMarker(
    val sessionId: String,
    val branch: String,
    val repo: String,
    val gitDir: String,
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
    private val sourceGitDir = source.resolve(".git").toRealPath()

    init {
        require(Files.isDirectory(source)) { "Repository does not exist" }
        git(source, sourceGitDir, "rev-parse", "--is-inside-work-tree")
        Files.createDirectories(root)
        Files.createDirectories(ownersDir())
    }

    fun create(sessionId: String, branch: String = "autodev/$sessionId"): WorkspaceStatus {
        require(sessionId.isNotBlank()) { "sessionId is required" }
        val path = worktreePath(sessionId)
        if (Files.exists(path)) {
            val marker = readMarker(sessionId)
            if (marker == null) {
                recoverPartial(sessionId, branch, path)
                return status(sessionId)
            }
            require(marker.sessionId == sessionId) { "Worktree belongs to another session" }
            requireRecordedRepo(marker)
            return status(sessionId)
        }
        try {
            git(source, sourceGitDir, "worktree", "add", "-b", branch, path.toString())
        } catch (failure: Exception) {
            if (Files.isDirectory(path) && recoverable(path, branch)) {
                writeMarker(WorkspaceMarker(sessionId, branch, source.toString(), recordedGitDir(path).toString()))
            }
            throw failure
        }
        val gitDir = recordedGitDir(path)
        writeMarker(WorkspaceMarker(sessionId, branch, source.toString(), gitDir.toString()))
        return status(sessionId)
    }

    fun status(sessionId: String): WorkspaceStatus {
        val path = ownedPath(sessionId)
        val marker = readMarker(sessionId)!!
        val porcelain = git(path, Path.of(marker.gitDir), "status", "--porcelain")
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
        if (readMarker(sessionId) == null && Files.isDirectory(worktreePath(sessionId))) {
            recoverPartial(sessionId, "autodev/$sessionId", worktreePath(sessionId))
        }
        val path = ownedPath(sessionId)
        val marker = readMarker(sessionId)!!
        if (!force) {
            if (dirty(sessionId)) {
                throw WorkspaceConflict("工作区有未提交改动，默认拒绝销毁；需要显式 force")
            }
            if (unmergedCommits(marker.branch) > 0) {
                throw WorkspaceConflict("工作区分支仍有未合并提交，默认拒绝销毁；需要显式 force")
            }
        }
        try {
            if (force) git(source, sourceGitDir, "worktree", "remove", "--force", path.toString())
            else git(source, sourceGitDir, "worktree", "remove", path.toString())
        } catch (failure: Exception) {
            throw WorkspaceConflict(failure.message ?: "工作区仍有未提交改动，默认拒绝销毁")
        }
        try {
            git(source, sourceGitDir, "branch", if (force) "-D" else "-d", marker.branch)
        } catch (failure: Exception) {
            if (!force) throw WorkspaceConflict(failure.message ?: "工作区分支仍有未合并提交，默认拒绝销毁")
        }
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

    private fun recoverPartial(sessionId: String, branch: String, path: Path) {
        if (!recoverable(path, branch)) {
            throw WorkspaceConflict("Refusing to reuse a worktree this platform did not create")
        }
        writeMarker(WorkspaceMarker(sessionId, branch, source.toString(), recordedGitDir(path).toString()))
    }

    private fun recoverable(path: Path, branch: String): Boolean = try {
        val gitDir = recordedGitDir(path)
        git(path, gitDir, "rev-parse", "--abbrev-ref", "HEAD") == branch
    } catch (_: Exception) {
        false
    }

    private fun unmergedCommits(branch: String): Int {
        val base = git(source, sourceGitDir, "rev-parse", "--abbrev-ref", "HEAD")
        return git(source, sourceGitDir, "rev-list", "--count", "$base..$branch").toIntOrNull() ?: 0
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
        requireRecordedRepo(marker)
        recordedGitDir(path, marker)
        return path
    }

    private fun requireRecordedRepo(marker: WorkspaceMarker) {
        val recorded = Path.of(marker.repo).toRealPath()
        if (recorded != source) throw WorkspaceConflict("Worktree marker does not match the configured repository")
    }

    private fun recordedGitDir(path: Path, marker: WorkspaceMarker? = null): Path {
        val gitFile = path.resolve(".git")
        if (!Files.isRegularFile(gitFile, NOFOLLOW_LINKS)) throw WorkspaceConflict("Worktree .git file is missing")
        val text = Files.readString(gitFile).trim()
        if (!text.startsWith("gitdir:")) throw WorkspaceConflict("Worktree .git file is invalid")
        val raw = Path.of(text.removePrefix("gitdir:").trim())
        val gitDir = try {
            (if (raw.isAbsolute) raw else path.resolve(raw)).toRealPath()
        } catch (_: Exception) {
            throw WorkspaceConflict("Worktree gitdir does not match the recorded repository")
        }
        if (!gitDir.startsWith(sourceGitDir)) throw WorkspaceConflict("Worktree gitdir does not match the recorded repository")
        if (marker != null && gitDir != Path.of(marker.gitDir).toRealPath()) {
            throw WorkspaceConflict("Worktree gitdir does not match the recorded repository")
        }
        return gitDir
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

    private fun git(workTree: Path, gitDir: Path, vararg args: String): String {
        val command = listOf(
            "git",
            "--git-dir", gitDir.toString(),
            "--work-tree", workTree.toString(),
            "-c", "core.fsmonitor=false",
            "-c", "core.hooksPath=/dev/null",
            "-c", "diff.external=",
            "-c", "core.pager=cat",
        ) + args
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = thread(name = "autodev-git", isDaemon = true) {
            process.inputStream.bufferedReader().use { input ->
                val buffer = CharArray(1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    synchronized(output) {
                        val remaining = MAX_GIT_OUTPUT - output.length
                        if (remaining > 0) output.append(buffer, 0, minOf(read, remaining))
                    }
                }
            }
        }
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1_000)
            error("git ${args.joinToString(" ")} timed out")
        }
        reader.join(1_000)
        val text = synchronized(output) { output.toString() }
        if (process.exitValue() != 0) error(text.ifBlank { "git ${args.joinToString(" ")} failed" })
        return text.trim()
    }

    private companion object {
        const val MAX_GIT_OUTPUT = 1_048_576
    }
}
