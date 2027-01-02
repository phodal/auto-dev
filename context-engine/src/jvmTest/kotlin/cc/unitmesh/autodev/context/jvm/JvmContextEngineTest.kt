package cc.unitmesh.autodev.context.jvm

import cc.unitmesh.autodev.context.MemoryKind
import cc.unitmesh.autodev.context.TaskContextRequest
import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JvmContextEngineTest {
    @Test
    fun indexesAGitWorktreeAndPacksTaskContext() {
        val root = Files.createTempDirectory("context-engine")
        git(root, "init", "-q")
        Files.createDirectories(root.resolve("tests"))
        root.resolve("pay.rs").writeText("pub fn retry_payment() -> u8 { 1 }\n")
        root.resolve("charge.rs").writeText("pub fn charge() -> u8 { retry_payment() }\n")
        root.resolve("tests/pay.rs").writeText("fn test_retry_payment() { assert_eq!(retry_payment(), 2); }\n")
        root.resolve("README.md").writeText("# Payment guide\nAlways call retry_payment.\n")
        git(root, "add", ".")
        git(root, "commit", "-qm", "Add payment")
        root.resolve("pay.rs").writeText("pub fn retry_payment() -> u8 { 2 }\n")
        git(root, "commit", "-qam", "Change payment retry", "-m", "avoid duplicate payment during timeout")

        val memoryFile = root.resolve("memory.json")
        val engine = openJvmContextEngine(root, memoryFile, workspaceName = "pay", allowMemora = false)
        val stored = engine.memoryStore().store("When changing retry_payment, run the payment tests.", MemoryKind.PROCEDURAL)
        engine.memoryStore().review(stored.id, true)

        val snapshot = engine.index()
        assertTrue(snapshot.files >= 4)
        assertTrue(snapshot.symbols >= 2)
        assertTrue(!snapshot.head.isNullOrBlank())

        val packed = engine.assemble(
            TaskContextRequest("为什么修改 retry_payment", intent = "auto", budgetBytes = 8192),
        )
        assertEquals("why", packed.intent)
        assertTrue(packed.evidence.any { it.path == "pay.rs" || it.source == "code" }, packed.evidence.toString())
        assertTrue(packed.evidence.any { it.source == "commit" }, packed.evidence.toString())
        assertTrue(packed.usedBytes <= 8192)

        val reopened = openJvmContextEngine(root, memoryFile, workspaceName = "pay", allowMemora = false)
        assertEquals(1, reopened.memoryStore().list().count { it.id == stored.id })
    }

    @Test
    fun pendingMemoryFileIsNotIndexedAsSource() {
        val root = Files.createTempDirectory("context-memory")
        git(root, "init", "-q")
        root.resolve("pay.rs").writeText("pub fn retry_payment() -> u8 { 1 }\n")
        git(root, "add", ".")
        git(root, "commit", "-qm", "Add payment")
        val memoryFile = root.resolve("memory.json")
        val engine = openJvmContextEngine(root, memoryFile, workspaceName = "pay", allowMemora = false)
        engine.memoryStore().store("UNIQUE_PENDING_MEMORY_TOKEN retry_payment", MemoryKind.PROCEDURAL)
        val packed = engine.assemble(TaskContextRequest("UNIQUE_PENDING_MEMORY_TOKEN", budgetBytes = 8192))
        assertTrue(packed.evidence.none { it.path == "memory.json" }, packed.evidence.toString())
        assertTrue(packed.evidence.none { it.excerpt.orEmpty().contains("UNIQUE_PENDING_MEMORY_TOKEN") }, packed.evidence.toString())
    }

    @Test
    fun memoryCreatedAfterOpeningViaAnAliasStaysExcluded() {
        val base = Files.createTempDirectory("context-alias")
        try {
            val repo = Files.createDirectory(base.resolve("repo"))
            val alias = Files.createSymbolicLink(base.resolve("alias"), repo)
            val file = alias.resolve("memory.json")
            val temp = alias.resolve("memory.json.tmp")
            val snapshot = JvmWorkspaceSnapshot(repo, setOf(file, temp))
            repo.resolve("keep.kt").writeText("val keep = true")
            assertEquals(listOf("keep.kt"), snapshot.files().map { it.path })
            file.writeText("pending")
            temp.writeText("pending replacement")
            assertEquals(listOf("keep.kt"), snapshot.files().map { it.path })
        } finally { base.toFile().deleteRecursively() }
    }

    @Test
    fun parseLogKeepsNumstatWithTheCommitThatProducedIt() {
        val raw = """
            COMMIT${'\u001f'}aaa${'\u001f'}bbb${'\u001f'}2026-12-18T00:00:00Z${'\u001f'}first${'\u001f'}body one
            1	2	pay.rs
            COMMIT${'\u001f'}ccc${'\u001f'}aaa${'\u001f'}2026-12-18T01:00:00Z${'\u001f'}second${'\u001f'}
            3	0	charge.rs
        """.trimIndent()
        val commits = parseLog(raw)
        assertEquals(2, commits.size)
        assertEquals("aaa", commits[0].sha)
        assertEquals(listOf("pay.rs"), commits[0].files)
        assertEquals(1, commits[0].insertions)
        assertEquals(2, commits[0].deletions)
        assertEquals("ccc", commits[1].sha)
        assertEquals(listOf("charge.rs"), commits[1].files)
        assertEquals(3, commits[1].insertions)
    }

    private fun git(root: java.nio.file.Path, vararg args: String) {
        val command = mutableListOf(
            "git", "-C", root.toString(),
            "-c", "user.name=Test",
            "-c", "user.email=test@example.invalid",
            "-c", "commit.gpgSign=false",
        )
        command += args
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { output }
    }
}
