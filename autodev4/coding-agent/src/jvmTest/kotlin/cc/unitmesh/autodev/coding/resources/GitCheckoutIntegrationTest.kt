package cc.unitmesh.autodev.coding.resources

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class GitCheckoutIntegrationTest {
    @Test
    fun detachedCheckoutMatchesAnUnpackedAnnotatedTag() {
        val root = Files.createTempDirectory("git-checkout-")
        try {
            git(root, "init", "--quiet")
            git(root, "config", "user.name", "AutoDev Test")
            git(root, "config", "user.email", "autodev@example.invalid")
            Files.writeString(root.resolve("file.txt"), "tag target\n")
            git(root, "add", "file.txt")
            git(root, "commit", "--quiet", "-m", "tag target")
            git(root, "tag", "-a", "v1", "-m", "v1")
            val tagObject = git(root, "rev-parse", "refs/tags/v1").trim()
            val commit = git(root, "rev-parse", "HEAD").trim()
            git(root, "checkout", "--quiet", "--detach", "v1")

            assertNotEquals(commit, tagObject)
            val gitDir = root.resolve(".git")
            val packedRefs = gitDir.resolve("packed-refs")
            assertFalse(Files.exists(packedRefs) && Files.readString(packedRefs).contains("refs/tags/v1"))
            val read: (String) -> String? = { relative ->
                val path = gitDir.resolve(relative).normalize()
                if (!path.startsWith(gitDir) || !Files.isRegularFile(path)) null else Files.readString(path)
            }
            val readObject: (String) -> String? = { objectId ->
                val payload = git(root, "cat-file", "tag", objectId)
                "tag ${payload.encodeToByteArray().size}\u0000$payload"
            }

            assertTrue(gitCheckoutMatches("v1", read, readObject))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun git(root: Path, vararg args: String): String {
        val process = ProcessBuilder(
            listOf("git", "-C", root.toString(), "-c", "commit.gpgSign=false", "-c", "tag.gpgSign=false") + args,
        ).start()
        val output = process.inputStream.readBytes().decodeToString()
        val error = process.errorStream.readBytes().decodeToString()
        check(process.waitFor() == 0) { "git ${args.joinToString(" ")} failed: $error" }
        return output
    }
}
