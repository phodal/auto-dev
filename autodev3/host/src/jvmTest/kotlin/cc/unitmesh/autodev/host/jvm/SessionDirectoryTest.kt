package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.host.*
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.*

class SessionDirectoryTest {
    private fun fixture(test: suspend (Path, ExecutionBinding) -> Unit) = runTest {
        val root = Files.createTempDirectory("autodev3-session-").toRealPath()
        try {
            val workspace = Files.createDirectory(root.resolve("repo"))
            test(root.resolve("sessions"), ExecutionBinding("owner", "123", "local", workspace.toString()))
        } finally {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }

    @Test fun branchesAndEditsSurviveReopenAndAppendWithoutTrailingNewline() = fixture { home, binding ->
        val log = home.resolve(binding.sessionId).resolve("session.jsonl")
        val entries = SessionDirectory.open(home, binding).use { directory ->
            with(directory.manager) {
                val root = appendMessage(Message.user("question").fields)
                appendMessage(Message.user("first attempt").fields)
                branchWithSummary(root, "retry")
                appendContextEdit(root, buildJsonObject { put("content", "edited") })
                appendCompaction("short", null, 12)
                resetLeaf()
                appendCustomEntry("extension")
                getEntries()
            }
        }
        val before = Files.readString(log)
        assertFalse(before.endsWith("\n"))
        SessionDirectory.open(home, binding).use { directory ->
            with(directory.manager) {
                assertEquals(entries, getEntries())
                assertEquals(2, getTree().size)
                assertEquals(2, getTree().first().children.size)
                branch(entries[3].getValue("id").jsonPrimitive.content)
                assertEquals("edited", Message(buildSessionContext().messages.first()).text)
                appendMessage(Message.user("again").fields)
                assertEquals("$before\n$leafEntry", Files.readString(log))
            }
        }
        SessionDirectory.open(home, binding).use { assertEquals(entries.size + 1, it.manager.entryCount) }
    }

    @Test fun explicitSelectionSurvivesRestartUntilANewerRecordIsWritten() = fixture { home, binding ->
        val log = home.resolve(binding.sessionId).resolve("session.jsonl")
        val selected = SessionDirectory.open(home, binding).use { directory ->
            val first = directory.manager.appendMessage(Message.user("first").fields)
            directory.manager.appendMessage(Message.user("old tip").fields)
            val text = Files.readString(log)
            directory.manager.branch(first)
            assertEquals(text, Files.readString(log))
            first
        }
        val fresh = SessionDirectory.open(home, binding).use { directory ->
            assertEquals(selected, directory.manager.leafId)
            directory.manager.appendMessage(Message.user("new tip").fields)
        }
        SessionDirectory.open(home, binding).use { directory ->
            assertEquals(fresh, directory.manager.leafId)
            assertEquals(2, directory.manager.getChildren(selected).size)
            directory.manager.resetLeaf()
        }
        val closed = SessionDirectory.open(home, binding).use { directory ->
            assertNull(directory.manager.leafId)
            assertTrue(directory.manager.buildSessionContext().messages.isEmpty())
            directory.manager
        }
        assertFailsWith<IllegalStateException> { closed.branch(fresh) }
        assertNull(closed.leafId)
    }

    @Test fun rejectsCorruptionWithoutChangingHistoryOrKeepingTheLock() = fixture { home, binding ->
        val dir = home.resolve(binding.sessionId)
        val log = dir.resolve("session.jsonl")
        val header = SessionDirectory.open(home, binding).use { it.manager.header }
        val scope = Files.readString(dir.resolve("binding.json"))
        val root = """{"type":"message","id":"1","parentId":null,"message":{"role":"user","content":"ok"}}"""
        val valid = "$header\n$root"
        fun reject(bytes: ByteArray) {
            Files.write(log, bytes)
            assertFails { SessionDirectory.open(home, binding).close() }
            assertContentEquals(bytes, Files.readAllBytes(log))
            assertEquals(scope, Files.readString(dir.resolve("binding.json")))
            Files.writeString(log, valid)
            SessionDirectory.open(home, binding).use { assertEquals("1", it.manager.leafId) }
        }
        val badFields = mapOf(
            "type" to JsonPrimitive("message"), "id" to JsonPrimitive(123), "cwd" to JsonPrimitive("other"),
            "version" to JsonPrimitive("3"), "timestamp" to JsonNull
        )
        for ((field, value) in badFields) {
            reject(JsonObject(header + (field to value)).toString().encodeToByteArray())
        }
        reject(byteArrayOf())
        reject(valid.encodeToByteArray().also { it[it.lastIndexOf('k'.code.toByte())] = -1 })
        fun child(id: String? = "2", parent: String? = "1") = buildJsonObject {
            put("type", "custom")
            put("customType", "note")
            if (id != null) put("id", id)
            if (parent != null) put("parentId", parent)
        }
        fun rejectEntry(entry: String) = reject("$valid\n$entry".encodeToByteArray())
        for (bad in listOf(root, "null", "{", "[]", "{\"type\":\"message\"", "{\n${child()}")) rejectEntry(bad)
        rejectEntry("""{"type":"custom","id":"2","parentId":"1","customType":"note","data":broken}""")
        for (bad in listOf(
            child(id = null), child(" "), child(binding.sessionId), child(parent = null), child(parent = "2"),
            child(parent = binding.sessionId), child(parent = "missing"), JsonObject(child() - "type"),
            JsonObject(child() + ("id" to JsonPrimitive(2))), JsonObject(child() + ("parentId" to JsonPrimitive(1))),
            JsonObject(child() + ("type" to JsonPrimitive("session"))), JsonObject(child() + ("type" to JsonPrimitive("message")))
        )) rejectEntry(bad.toString())
        rejectEntry("${child(parent = "3")}\n${child("3")}")
        for (message in listOf(
            "null", "[]", "{}", """{"role":3}""", """{"role":" "}""", """{"role":"user"}""",
            """{"role":"user","content":false}""", """{"role":"assistant","content":[{"type":"text"}]}"""
        )) {
            rejectEntry("""{"type":"message","id":"2","parentId":"1","message":$message}""")
        }
    }

    @Test fun failedAppendsLeaveTheTreeAndExistingBytesUntouched() = fixture { home, binding ->
        val log = home.resolve(binding.sessionId).resolve("session.jsonl")
        SessionDirectory.open(home, binding).use { directory ->
            val manager = directory.manager
            val header = Files.readString(log)
            assertFails { manager.appendMessage(buildJsonObject {}) }
            assertEquals(header, Files.readString(log))
            Files.writeString(log, "$header\n{")
            assertFails { manager.appendSessionInfo("blocked") }
            assertEquals(0, manager.entryCount)
            assertEquals("$header\n{", Files.readString(log))
            Files.writeString(log, header)
            manager.appendSessionInfo("recovered")
        }
        SessionDirectory.open(home, binding).use { assertEquals("recovered", it.manager.sessionName) }
    }

    @Test fun refusesUnownedDirectoriesAndMissingJournals() = fixture { home, binding ->
        val dir = Files.createDirectories(home.resolve(binding.sessionId))
        val unrelated = Files.writeString(dir.resolve("keep"), "original")
        val posix = "posix" in dir.fileSystem.supportedFileAttributeViews()
        if (posix) Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-x---"))
        assertFails { SessionDirectory.open(home, binding).close() }
        if (posix) assertEquals("rwxr-x---", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)))
        assertEquals("original", Files.readString(unrelated))
        assertTrue(Files.notExists(dir.resolve("binding.json")))
        val other = binding.copy(sessionId = "other")
        SessionDirectory.open(home, other).close()
        val log = home.resolve("other/session.jsonl")
        Files.delete(log)
        assertFails { SessionDirectory.open(home, other).close() }
        assertTrue(Files.notExists(log))
    }

    @Test fun rejectsRedirectedStorageBeforeCreatingOrAppending() = fixture { home, binding ->
        val workspace = Path.of(binding.workspace)
        assertFails { SessionDirectory.open(workspace.resolve("new"), binding).close() }
        if (java.io.File.separatorChar != '/') return@fixture
        val alias = Files.createSymbolicLink(home.resolveSibling("alias"), workspace)
        assertFails { SessionDirectory.open(alias.resolve("new/nested"), binding).close() }
        assertTrue(Files.notExists(workspace.resolve("new")))
        val target = Files.writeString(workspace.resolve("target"), "keep")
        val log = home.resolve(binding.sessionId).resolve("session.jsonl")
        SessionDirectory.open(home, binding).use { directory ->
            Files.delete(log)
            Files.createSymbolicLink(log, target)
            assertFails { directory.manager.appendMessage(Message.user("blocked").fields) }
            assertEquals(0, directory.manager.entryCount)
        }
        assertFails { SessionDirectory.open(home, binding).close() }
        assertEquals("keep", Files.readString(target))
    }

    @Test fun canonicalizesAnAliasedParentOutsideTheWorkspace() = fixture { home, binding ->
        if (java.io.File.separatorChar != '/') return@fixture
        val base = Files.createDirectory(home.resolveSibling("outside"))
        val alias = Files.createSymbolicLink(home.resolveSibling("temporary"), base)
        SessionDirectory.open(alias.resolve("sessions"), binding).use {
            it.manager.appendMessage(Message.user("hello").fields)
        }
        SessionDirectory.open(base.resolve("sessions"), binding).use { assertEquals(1, it.manager.entryCount) }
    }

    @Test fun foreignOrUnclaimedOperationsCannotPublishOrReplaceAResult() = fixture { home, binding ->
        val op = Operation(binding, OperationKey(binding.sessionId, "a", "c"), "edit", "1", Effect.WRITE, buildJsonObject {})
        val result = ToolResult.text("confirmed")
        SessionDirectory.open(home, binding).use { directory ->
            val store = directory.receipts
            for (scope in listOf(binding.copy(principal = "other"), binding.copy(target = "remote"),
                binding.copy(workspace = "other"), binding.copy(sessionId = "other"))) {
                val foreign = op.copy(binding = scope, key = op.key.copy(session = scope.sessionId))
                assertFailsWith<IllegalArgumentException> { store.lookup(foreign) }
                assertFailsWith<IllegalArgumentException> { store.claim(foreign) }
                assertFailsWith<IllegalArgumentException> { store.complete(foreign, result) }
                assertFailsWith<IllegalArgumentException> { store.release(foreign) }
            }
            assertFailsWith<IllegalStateException> { store.complete(op, result) }
            assertFailsWith<IllegalStateException> { store.release(op) }
            assertEquals(Receipt.Missing, store.claim(op))
            store.complete(op, result)
            for (other in listOf(op, op.copy(version = "2"), op.copy(key = op.key.copy(callId = "unknown")))) {
                assertFailsWith<IllegalStateException> { store.complete(other, ToolResult.text("replacement")) }
                assertFailsWith<IllegalStateException> { store.release(other) }
            }
        }
        SessionDirectory.open(home, binding).use { assertEquals(Receipt.Completed(result), it.receipts.lookup(op)) }
    }

    @Test fun unstartedClaimCanBeReleasedAndUnknownIntentsSurviveRestart() = fixture { home, binding ->
        val op = Operation(binding, OperationKey(binding.sessionId, "a", "c"), "edit", "1", Effect.WRITE, buildJsonObject {})
        val pending = op.copy(key = op.key.copy(callId = "pending"))
        SessionDirectory.open(home, binding).use { directory ->
            val store = directory.receipts
            assertEquals(Receipt.Missing, store.claim(op))
            assertFailsWith<IllegalStateException> { store.release(op.copy(version = "2")) }
            assertEquals(Receipt.Unknown, store.lookup(op))
            store.release(op)
            assertEquals(Receipt.Missing, store.lookup(op))
            assertEquals(Receipt.Missing, store.claim(op))
            store.complete(op, ToolResult.text("confirmed"))
            assertFailsWith<IllegalStateException> { store.release(op) }
            assertEquals(Receipt.Missing, store.claim(pending))
        }
        SessionDirectory.open(home, binding).use { directory ->
            assertEquals(Receipt.Completed(ToolResult.text("confirmed")), directory.receipts.lookup(op))
            assertEquals(Receipt.Unknown, directory.receipts.lookup(pending))
            assertEquals(Receipt.Missing, directory.receipts.claim(op.copy(key = op.key.copy(callId = "released"))))
            directory.receipts.release(op.copy(key = op.key.copy(callId = "released")))
        }
        SessionDirectory.open(home, binding).use { directory ->
            assertEquals(Receipt.Unknown, directory.receipts.lookup(pending))
            assertEquals(Receipt.Missing, directory.receipts.lookup(op.copy(key = op.key.copy(callId = "released"))))
            assertEquals(Receipt.Completed(ToolResult.text("confirmed")), directory.receipts.lookup(op))
        }
    }

    @Test fun concurrentFileClaimsAndReleasesStayExclusive() = fixture { home, binding ->
        val op = Operation(binding, OperationKey(binding.sessionId, "a", "c"), "edit", "1", Effect.WRITE, buildJsonObject {})
        SessionDirectory.open(home, binding).use { directory ->
            val store = directory.receipts
            val claimed = coroutineScope { List(8) { async { store.claim(op) } }.awaitAll() }
            assertEquals(1, claimed.count { it == Receipt.Missing })
            assertEquals(7, claimed.count { it == Receipt.Unknown })
            val released = coroutineScope { List(4) { async { runCatching { store.release(op) } } }.awaitAll() }
            assertEquals(1, released.count { it.isSuccess })
            assertEquals(Receipt.Missing, store.lookup(op))
            assertEquals(Receipt.Missing, store.claim(op))
            store.complete(op, ToolResult.text("done"))
            assertFailsWith<IllegalStateException> { store.release(op) }
            assertEquals(Receipt.Completed(ToolResult.text("done")), store.lookup(op))
        }
    }

    @Test fun fileAbortAfterClaimReleasesIntentAndDispatchFailureStaysUnknown() = fixture { home, binding ->
        val model = Model("fixture", "local", "test")
        val args = buildJsonObject { put("path", "note") }
        val call = ToolCall("c1", "write", args)
        fun tool(execute: suspend () -> ToolResult) = AgentTool(
            ToolDeclaration("write", "write", Json.parseToJsonElement(
                """{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}"""
            ).jsonObject)
        ) { _, _, _, _ -> execute() }
        suspend fun invoke(bound: AgentTool, signal: AbortSignal = AbortSignal()) = runToolCall(
            call, Message.assistant(model, listOf(call.fields)), AgentContext(tools = listOf(bound)), signal = signal
        )
        SessionDirectory.open(home, binding).use { directory ->
            var runs = 0
            val signal = AbortSignal()
            val store = directory.receipts
            val receipts = object : ReceiptStore {
                override suspend fun lookup(operation: Operation) = store.lookup(operation)
                override suspend fun claim(operation: Operation): Receipt {
                    val previous = store.claim(operation)
                    if (previous == Receipt.Missing) signal.abort()
                    return previous
                }
                override suspend fun complete(operation: Operation, result: ToolResult) = store.complete(operation, result)
                override suspend fun release(operation: Operation) = store.release(operation)
            }
            val bound = Registration(tool { runs++; ToolResult.text("ok") }, Effect.WRITE, "1")
                .bind(binding, { Permission.Allow }, receipts) { "attempt" }
            val operation = Operation(binding, OperationKey(binding.sessionId, "attempt", "c1"), "write", "1", Effect.WRITE, args)
            assertEquals("Operation aborted", invoke(bound, signal).message().text)
            assertEquals(0, runs)
            assertEquals(Receipt.Missing, store.lookup(operation))
            assertEquals("ok", invoke(bound).message().text)
            assertEquals(1, runs)
            assertIs<Receipt.Completed>(store.lookup(operation))

            var failed = 0
            val lost = Registration(tool { failed++; error("Lost connection") }, Effect.WRITE, "1")
                .bind(binding, { Permission.Allow }, store) { "attempt" }
            val lostCall = ToolCall("c2", "write", args)
            val lostOp = operation.copy(key = operation.key.copy(callId = "c2"))
            suspend fun invokeLost() = runToolCall(
                lostCall, Message.assistant(model, listOf(lostCall.fields)), AgentContext(tools = listOf(lost))
            )
            assertContains(invokeLost().message().text, "Lost connection")
            assertEquals(Receipt.Unknown, store.lookup(lostOp))
            assertContains(invokeLost().message().text, "outcome unknown")
            assertEquals(1, failed)
        }
    }
}
