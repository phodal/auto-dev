package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.host.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import kotlin.test.*

class SessionSelectionInteropTest {
    private class Session(root: Path) {
        val home = root.resolve("sessions")
        val binding = ExecutionBinding("owner", "123", "local", Files.createDirectory(root.resolve("repo")).toString())
        val log = home.resolve(binding.sessionId).resolve("session.jsonl")
        val selection = log.resolveSibling("selection.json")
        val first: String
        val tip: String

        init {
            SessionDirectory.open(home, binding).use {
                first = it.manager.appendCustomEntry("first", JsonPrimitive("\u03bb".repeat(5000)))
                tip = it.manager.appendCustomEntry("second")
                it.manager.branch(first)
            }
        }

        fun reopen() = SessionDirectory.open(home, binding, createIfMissing = false)
        fun append(text: String) = Files.writeString(log, text, APPEND)
    }

    private fun fixture(test: suspend Session.() -> Unit) = runTest {
        val root = Files.createTempDirectory("autodev3-selection-").toRealPath()
        try {
            Session(root).test()
        } finally {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }

    @Test fun piRepairPreservesSelectionAndNextAppendUsesSelectedParent() = fixture {
        val bytes = Files.readAllBytes(log)
        val saved = Files.readAllBytes(selection)
        assertNotEquals('\n'.code.toByte(), bytes.last())
        append("\n")
        repeat(2) {
            reopen().use { assertEquals(first, it.manager.leafId) }
            assertContentEquals(bytes + '\n'.code.toByte(), Files.readAllBytes(log))
            assertContentEquals(saved, Files.readAllBytes(selection))
        }
        val next = reopen().use { it.manager.appendCustomEntry("next") }
        reopen().use {
            assertEquals(next, it.manager.leafId)
            assertEquals(JsonPrimitive(first), it.manager.leafEntry?.get("parentId"))
        }
    }

    @Test fun resetSurvivesRepairUntilForeignAppend() = fixture {
        reopen().use { it.manager.resetLeaf() }
        append("\n")
        reopen().use { assertNull(it.manager.leafId) }
        append("""{"type":"custom","id":"third","parentId":"$tip","customType":"note"}""" + "\n")
        reopen().use { assertEquals("third", it.manager.leafId) }
    }

    @Test fun onlyOneMissingLfCanBeRepaired() = fixture {
        val text = Files.readString(log)
        for (suffix in listOf(" ", "\r", "\r\n", "\n\n")) {
            Files.writeString(log, text + suffix)
            reopen().use { assertEquals(tip, it.manager.leafId) }
        }
        Files.writeString(log, text + "\n")
        reopen().use { it.manager.resetLeaf() }
        append("\n")
        reopen().use { assertEquals(tip, it.manager.leafId) }
    }

    @Test fun changedPrefixCannotPassAsRepairOrAppend() = fixture {
        val original = Files.readString(log)
        val changed = original.replace("second", "edited")
        assertNotEquals(original, changed)
        for (text in listOf(original.dropLast(1), original + "\n{", changed, changed + "\n",
            changed + "\n" + """{"type":"custom","id":"third","parentId":"$tip","customType":"note"}""")) {
            Files.writeString(log, text)
            assertFails { reopen().close() }
            assertEquals(text, Files.readString(log))
        }
        Files.writeString(log, original)
        reopen().use { assertEquals(first, it.manager.leafId) }
    }

    @Test fun legacyRequiresExactSizeAndInvalidDigestCannotDowngrade() = fixture {
        val legacy = buildJsonObject {
            put("sessionId", binding.sessionId)
            put("bytes", Files.size(log))
            put("leafId", first)
        }
        Files.writeString(selection, JsonObject(legacy + ("sha256" to JsonNull)).toString())
        assertFailsWith<IllegalArgumentException> { reopen().close() }
        Files.writeString(selection, legacy.toString())
        reopen().use { assertEquals(first, it.manager.leafId) }
        append("\n")
        reopen().use { assertEquals(tip, it.manager.leafId) }
    }

    @Test fun repairDoesNotChangeBindingOrReceipts() = fixture {
        val op = Operation(binding, OperationKey(binding.sessionId, "attempt", "call"), "edit", "1", Effect.WRITE, buildJsonObject {})
        val pending = op.copy(key = op.key.copy(callId = "pending"))
        val result = ToolResult.text("done")
        reopen().use {
            assertEquals(Receipt.Missing, it.receipts.claim(op))
            it.receipts.complete(op, result)
            assertEquals(Receipt.Missing, it.receipts.claim(pending))
        }
        append("\n")
        val foreign = binding.copy(principal = "other")
        assertFailsWith<IllegalArgumentException> { SessionDirectory.open(home, foreign, false).close() }
        reopen().use {
            assertEquals(first, it.manager.leafId)
            assertEquals(Receipt.Completed(result), it.receipts.claim(op))
            assertEquals(Receipt.Unknown, it.receipts.claim(pending))
            assertEquals(Receipt.Conflict, it.receipts.claim(op.copy(version = "2")))
            assertFailsWith<IllegalArgumentException> { it.receipts.lookup(op.copy(binding = foreign)) }
        }
    }
}
