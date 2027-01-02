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

    private fun git(cwd: java.nio.file.Path, vararg args: String) {
        val process = ProcessBuilder(listOf("git", "-C", cwd.toString()) + args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(15, TimeUnit.SECONDS) && process.exitValue() == 0) { output }
    }
}
