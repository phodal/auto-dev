package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.tools.DirectoryEntry
import cc.unitmesh.autodev.coding.tools.GrepLine
import cc.unitmesh.autodev.coding.tools.GrepQuery
import cc.unitmesh.autodev.coding.tools.OperationContext
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class JvmSearchOperationsTest {
    private val context = OperationContext("search", AbortSignal())
    private val query = GrepQuery("needle", null, false, false, 0)

    private fun inWorkspace(block: suspend (Path, JvmSearchOperations) -> Unit) = runBlocking {
        val temp = Files.createTempDirectory("autodev-search")
        val root = Files.createDirectory(temp.resolve("project"))
        try {
            block(root, JvmSearchOperations(root))
        } finally {
            Files.walk(temp).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    @Test
    fun inheritedAndNestedIgnoreRulesAlsoApplyToExplicitPaths() = inWorkspace { root, search ->
        Files.writeString(root.resolve(".gitignore"), "*.tmp\nout/\n/src/skip.kt\n")
        val src = Files.createDirectory(root.resolve("src"))
        Files.writeString(src.resolve(".gitignore"), "!keep.tmp\n")
        Files.createDirectory(src.resolve("empty"))
        for (name in listOf("skip.kt", "keep.tmp", "drop.tmp", "main.kt")) {
            Files.writeString(src.resolve(name), "needle")
        }
        for (name in listOf(".git", "out")) {
            Files.writeString(Files.createDirectory(root.resolve(name)).resolve("bad.kt"), "needle")
        }
        assertEquals(
            listOf(DirectoryEntry(".gitignore", false), DirectoryEntry("empty", true),
                DirectoryEntry("keep.tmp", false), DirectoryEntry("main.kt", false)),
            search.list(src.toString(), context)
        )
        assertEquals(listOf("src/main.kt"), search.find(".", "src/**/*.kt", 10, context))
        assertEquals(listOf("main.kt"), search.find("src", "*.kt", 10, context))
        assertEquals(1, search.find(".", "*", 1, context).size)
        assertTrue(search.find("out", "*", 10, context).isEmpty())
        assertTrue(search.find("src/skip.kt", "*", 10, context).isEmpty())
        assertFailsWith<IllegalArgumentException> { search.list(".git", context) }
    }

    @Test
    fun rejectsParentAbsoluteAndSymlinkEscapesAndSkipsLinksDuringTraversal() = inWorkspace { root, search ->
        val outside = Files.createDirectory(root.resolveSibling("project-other"))
        val secret = Files.writeString(outside.resolve("secret.txt"), "needle")
        Files.createSymbolicLink(root.resolve("alias"), outside)
        Files.createSymbolicLink(root.resolve("file.txt"), secret)
        Files.writeString(root.resolve("local.txt"), "safe")
        for (path in listOf("../project-other", outside.toString(), "alias", "alias/secret.txt", "file.txt")) {
            assertFailsWith<IllegalArgumentException> { search.find(path, "*", 10, context) }
            assertFailsWith<IllegalArgumentException> { search.list(path, context) }
            assertFailsWith<IllegalArgumentException> { search.grep(path, query, 10, context) }
        }
        assertEquals(listOf("local.txt"), search.find(".", "*.txt", 10, context))
        if (hasRipgrep()) assertTrue(search.grep(".", query, 10, context).isEmpty())
    }

    @Test
    fun grepHandlesArgumentsAsDataAndKeepsTrailingContextAtLimit() = inWorkspace { root, search ->
        val name = "a file; echo.txt"
        Files.writeString(root.resolve(name), "before\r\n-NEEDLE.* $(touch injected)\r\n-needle.* $(touch injected)\nafter\n")
        Files.writeString(root.resolve(".gitignore"), "ignored.txt\n")
        Files.writeString(root.resolve("ignored.txt"), "needle")
        Files.writeString(root.resolve("other.md"), "needle")
        if (!hasRipgrep()) {
            val error = assertFailsWith<UnsupportedOperationException> { search.grep(".", query, 1, context) }
            assertContains(error.message.orEmpty(), "ripgrep")
            return@inWorkspace
        }
        val literal = GrepQuery("-needle.* $(touch injected)", "*.txt", true, true, 1)
        assertEquals(
            listOf(
                GrepLine(name, 1, "before", false),
                GrepLine(name, 2, "-NEEDLE.* $(touch injected)"),
                GrepLine(name, 3, "-needle.* $(touch injected)", false)
            ),
            search.grep(".", literal, 1, context)
        )
        assertFalse(Files.exists(root.resolve("injected")))
        assertEquals(listOf(3), search.grep(".", query.copy(glob = "*.txt"), 10, context).map { it.lineNumber })
        assertEquals(listOf(4), search.grep(name, query.copy(pattern = "^af.er$"), 1, context).map { it.lineNumber })
        assertFailsWith<IllegalStateException> { search.grep(name, query.copy(pattern = "["), 1, context) }
    }

    private fun hasRipgrep() = System.getenv("PATH").orEmpty().split(':').any {
        val file = Path.of(it).resolve("rg")
        file.isAbsolute && Files.isExecutable(file) && Files.isRegularFile(file)
    }
}
