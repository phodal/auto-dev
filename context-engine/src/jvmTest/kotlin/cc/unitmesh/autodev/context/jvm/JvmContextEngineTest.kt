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
        val engine = openJvmContextEngine(root, memoryFile, workspaceName = "pay")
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

        val reopened = openJvmContextEngine(root, memoryFile, workspaceName = "pay")
        assertEquals(1, reopened.memoryStore().list().count { it.id == stored.id })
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
