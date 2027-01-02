package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.tools.OperationContext
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class GitPathGuardTest {
    @Test fun workspaceWritesCannotRewriteGitMetadata() {
        runBlocking {
            val root = Files.createTempDirectory("autodev-git-guard")
            Files.writeString(root.resolve(".git"), "gitdir: /tmp/elsewhere\n")
            val files = JvmFileOperations(root)
            val context = OperationContext("git-guard", AbortSignal())
            assertFailsWith<IllegalArgumentException> { files.write(".git", "gitdir: /tmp/forged\n", null, context) }
            assertFailsWith<IllegalArgumentException> { files.write(".git/config", "[core]\n", null, context) }
            val link = root.resolve("alias")
            Files.createSymbolicLink(link, root.resolve(".git"))
            assertFailsWith<IllegalArgumentException> { files.write("alias", "gitdir: /tmp/forged\n", null, context) }
            assertFalse(Files.readString(root.resolve(".git")).contains("forged"))
            root.toFile().deleteRecursively()
        }
    }
}
