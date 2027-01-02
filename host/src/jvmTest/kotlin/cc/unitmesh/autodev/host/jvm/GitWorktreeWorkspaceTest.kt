package cc.unitmesh.autodev.host.jvm

import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GitWorktreeWorkspaceTest {
    @Test fun twoSessionsUseIndependentWorktreesAndDirtyDestroyIsRejected() {
        val repo = Files.createTempDirectory("autodev-repo")
        val trees = Files.createTempDirectory("autodev-trees")
        git(repo, "init", "-q")
        git(repo, "config", "user.email", "dev@example.com")
        git(repo, "config", "user.name", "dev")
        Files.writeString(repo.resolve("README.md"), "base\n")
        git(repo, "add", ".")
        git(repo, "commit", "-qm", "init")
        val workspaces = GitWorktreeWorkspace(repo, trees)
        val first = workspaces.create("sess-a")
        val second = workspaces.create("sess-b")
        Files.writeString(first.path.resolve("only-a.txt"), "from-a")
        Files.writeString(second.path.resolve("only-b.txt"), "from-b")
        assertTrue(Files.exists(first.path.resolve("only-a.txt")))
        assertFalse(Files.exists(first.path.resolve("only-b.txt")))
        assertTrue(Files.exists(second.path.resolve("only-b.txt")))
        assertFalse(Files.exists(second.path.resolve("only-a.txt")))
        assertTrue(workspaces.dirty("sess-a"))
        assertFailsWith<WorkspaceConflict> { workspaces.destroy("sess-a") }
        assertFailsWith<WorkspaceConflict> { workspaces.enter("sess-a") }
        workspaces.enter("sess-a", acknowledgeDirty = true)
        workspaces.destroy("sess-a", force = true)
        assertTrue(Files.notExists(first.path))
        assertTrue(Files.exists(second.path.resolve("only-b.txt")))

        val foreign = trees.resolve("foreign")
        git(repo, "worktree", "add", "-b", "foreign-branch", foreign.toString())
        assertFailsWith<WorkspaceConflict> { workspaces.destroy("foreign") }
        assertTrue(Files.isDirectory(foreign))
        git(repo, "worktree", "remove", "--force", foreign.toString())
        repo.toFile().deleteRecursively()
        trees.toFile().deleteRecursively()
    }

    @Test fun rewritingGitFileIsRejectedAndStatusDoesNotFollowForgedGitDir() {
        val repo = Files.createTempDirectory("autodev-repo-pin")
        val trees = Files.createTempDirectory("autodev-trees-pin")
        val forged = Files.createTempDirectory("autodev-forged-repo")
        git(repo, "init", "-q")
        git(repo, "config", "user.email", "dev@example.com")
        git(repo, "config", "user.name", "dev")
        Files.writeString(repo.resolve("README.md"), "base\n")
        git(repo, "add", ".")
        git(repo, "commit", "-qm", "init")
        git(forged, "init", "-q")
        git(forged, "config", "user.email", "dev@example.com")
        git(forged, "config", "user.name", "dev")
        Files.writeString(forged.resolve("README.md"), "forged\n")
        git(forged, "add", ".")
        git(forged, "commit", "-qm", "forged")
        Files.writeString(forged.resolve("secret.txt"), "should-not-appear")
        val workspaces = GitWorktreeWorkspace(repo, trees)
        val created = workspaces.create("sess-pin")
        val files = JvmFileOperations(created.path)
        val context = cc.unitmesh.autodev.coding.tools.OperationContext("git-write", cc.unitmesh.autodev.ai.AbortSignal())
        kotlinx.coroutines.runBlocking {
            assertFailsWith<IllegalArgumentException> {
                files.write(".git", "gitdir: ${forged.resolve(".git")}\n", null, context)
            }
        }
        Files.writeString(created.path.resolve(".git"), "gitdir: ${forged.resolve(".git")}\n")
        assertFailsWith<WorkspaceConflict> { workspaces.status("sess-pin") }
        repo.toFile().deleteRecursively()
        trees.toFile().deleteRecursively()
        forged.toFile().deleteRecursively()
    }

    @Test fun defaultDestroyRefusesUnmergedCommits() {
        val repo = Files.createTempDirectory("autodev-repo-unmerged")
        val trees = Files.createTempDirectory("autodev-trees-unmerged")
        git(repo, "init", "-q")
        git(repo, "config", "user.email", "dev@example.com")
        git(repo, "config", "user.name", "dev")
        Files.writeString(repo.resolve("README.md"), "base\n")
        git(repo, "add", ".")
        git(repo, "commit", "-qm", "init")
        val workspaces = GitWorktreeWorkspace(repo, trees)
        val created = workspaces.create("sess-unmerged")
        Files.writeString(created.path.resolve("feature.txt"), "work\n")
        git(created.path, "add", ".")
        git(created.path, "commit", "-qm", "feature")
        assertFalse(workspaces.dirty("sess-unmerged"))
        assertFailsWith<WorkspaceConflict> { workspaces.destroy("sess-unmerged") }
        workspaces.destroy("sess-unmerged", force = true)
        repo.toFile().deleteRecursively()
        trees.toFile().deleteRecursively()
    }

    @Test fun partialWorktreeWithoutMarkerCanBeRecoveredAndDestroyed() {
        val repo = Files.createTempDirectory("autodev-repo-partial")
        val trees = Files.createTempDirectory("autodev-trees-partial")
        git(repo, "init", "-q")
        git(repo, "config", "user.email", "dev@example.com")
        git(repo, "config", "user.name", "dev")
        Files.writeString(repo.resolve("README.md"), "base\n")
        git(repo, "add", ".")
        git(repo, "commit", "-qm", "init")
        val path = trees.resolve("sess-partial")
        git(repo, "worktree", "add", "-b", "autodev/sess-partial", path.toString())
        val workspaces = GitWorktreeWorkspace(repo, trees)
        val recovered = workspaces.create("sess-partial")
        assertEquals(path.toAbsolutePath().normalize(), recovered.path)
        workspaces.destroy("sess-partial", force = true)
        assertTrue(Files.notExists(path))
        repo.toFile().deleteRecursively()
        trees.toFile().deleteRecursively()
    }

    @Test fun markerMustMatchRecordedRepository() {
        val repo = Files.createTempDirectory("autodev-repo-marker")
        val other = Files.createTempDirectory("autodev-repo-other")
        val trees = Files.createTempDirectory("autodev-trees-marker")
        git(repo, "init", "-q")
        git(repo, "config", "user.email", "dev@example.com")
        git(repo, "config", "user.name", "dev")
        Files.writeString(repo.resolve("README.md"), "base\n")
        git(repo, "add", ".")
        git(repo, "commit", "-qm", "init")
        git(other, "init", "-q")
        val workspaces = GitWorktreeWorkspace(repo, trees)
        workspaces.create("sess-marker")
        Files.writeString(
            trees.resolve(".owners").resolve("sess-marker.json"),
            """{"sessionId":"sess-marker","branch":"autodev/sess-marker","repo":"$other","gitDir":"${repo.resolve(".git")}","createdBy":"autodev4"}""",
        )
        assertFailsWith<WorkspaceConflict> { workspaces.status("sess-marker") }
        repo.toFile().deleteRecursively()
        other.toFile().deleteRecursively()
        trees.toFile().deleteRecursively()
    }

    private fun git(cwd: java.nio.file.Path, vararg args: String) {
        val process = ProcessBuilder(listOf("git", "-C", cwd.toString()) + args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(15, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
    }
}
