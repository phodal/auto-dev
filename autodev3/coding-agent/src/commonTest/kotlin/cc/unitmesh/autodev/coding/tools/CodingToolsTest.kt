package cc.unitmesh.autodev.coding.tools

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class CodingToolsTest {
    private class MemoryFiles(var value: String? = null) : FileOperations {
        var reads = 0
        var writes = 0
        var afterRead: (OperationContext) -> Unit = {}
        override suspend fun read(path: String, context: OperationContext): String {
            reads++
            val snapshot = value ?: error("ENOENT $path")
            afterRead(context)
            return snapshot
        }

        override suspend fun write(path: String, content: String, expectedContent: String?, context: OperationContext) {
            context.checkActive()
            check(expectedContent == null || expectedContent == value) { "stale edit" }
            writes++
            value = content
        }
    }

    private suspend fun AgentTool.call(
        args: String, signal: AbortSignal = AbortSignal(), update: ToolUpdate = {}
    ): ToolOutcome {
        val call = ToolCall("call-1", name, Json.parseToJsonElement(args).jsonObject)
        return runToolCall(call, Message.assistant(Model("test", "memory", "test"), listOf(call.fields)),
            AgentContext(tools = listOf(this)), signal = signal, update = update)
    }

    @Test fun readAndWriteUseTextAndOneBasedRanges() = runTest {
        val files = MemoryFiles()
        val read = createReadTool(files)
        assertTrue(read.call("""{"path":"a"}""").isError)
        val write = createWriteTool(files).call("""{"path":"a","content":"a\nb\nc\n"}""")
        assertFalse(write.isError)
        assertEquals("a\nb\nc\n", files.value)
        val part = read.call("""{"path":"a","offset":2,"limit":1}""")
        assertEquals("b\n\n[2 more lines in file. Use offset=3 to continue.]", part.message().text)
        assertEquals(part.message().text, part.result.fields.string("structuredContent"))
        assertEquals("c\n", read.call("""{"path":"a","offset":3}""").message().text)
        assertTrue(read.call("""{"path":"a","offset":5}""").isError)
        files.value = "x".repeat(DEFAULT_MAX_BYTES + 1)
        val huge = read.call("""{"path":"a"}""")
        assertContains(huge.message().text, "exceeds")
        val cut = huge.result.fields.getValue("details").jsonObject.getValue("truncation").jsonObject
        assertEquals(JsonPrimitive(true), cut["firstLineExceedsLimit"])
    }

    @Test fun editsUseOneSnapshotAndPreserveBomAndMixedEndings() = runTest {
        val files = MemoryFiles("\uFEFFone\r\ntwo\nthree\r\n")
        val outcome = createEditTool(files).call("""{"path":"a","edits":[
            {"oldText":"two","newText":"b\nc"},{"oldText":"one","newText":"two\nA"}]}""")
        assertFalse(outcome.isError, outcome.message().text)
        assertEquals(1, files.reads)
        assertEquals(1, files.writes)
        assertEquals("\uFEFFtwo\r\nA\r\nb\nc\nthree\r\n", files.value)
        val details = outcome.result.fields.getValue("details").jsonObject
        assertEquals(JsonPrimitive(1), details["firstChangedLine"])
        assertContains(details.text("patch"), "--- a\n+++ a\n@@")
        assertContains(details.text("diff"), "+2 A")
    }

    @Test fun invalidEditsNeverWrite() = runTest {
        val files = MemoryFiles("abc abc def")
        val edit = createEditTool(files)
        val invalid = listOf(
            "[]" to "edits",
            """[{"oldText":"","newText":"x"}]""" to "empty",
            """[{"oldText":"abc","newText":"x"}]""" to "unique",
            """[{"oldText":"def","newText":"def"}]""" to "identical",
            """[{"oldText":"def","newText":"x"},{"oldText":"ef","newText":"y"}]""" to "overlap",
            """[{"oldText":"def","newText":"x"},{"oldText":"x","newText":"y"}]""" to "edits[1]"
        )
        for ((items, reason) in invalid) {
            val outcome = edit.call("""{"path":"a","edits":$items}""")
            assertTrue(outcome.isError, items)
            assertContains(outcome.message().text, reason)
        }
        assertEquals(0, files.writes)
    }

    @Test fun preparationKeepsTranscriptAndSupportsLegacyAndStringifiedInput() = runTest {
        val files = MemoryFiles("abc")
        val args = buildJsonObject {
            put("path", "a")
            put("edits", """{"oldText":"a","newText":"A"}""")
            put("oldText", "c")
            put("newText", "C")
        }
        val edit = createEditTool(files)
        assertEquals(2, edit.prepareArguments(args).objects("edits").size)
        assertFalse(edit.call(args.toString()).isError)
        assertEquals("AbC", files.value)
        assertTrue(args["edits"] is JsonPrimitive)
        assertEquals("c", args.string("oldText"))
    }

    @Test fun abortedAndStaleEditsDoNotOverwrite() = runTest {
        val files = MemoryFiles("old")
        val edit = createEditTool(files)
        val args = """{"path":"f","oldText":"old","newText":"new"}"""
        files.afterRead = { it.signal.abort() }
        assertContains(edit.call(args).message().text, "aborted")
        files.afterRead = { files.value = "changed elsewhere" }
        assertContains(edit.call(args).message().text, "stale edit")
        assertEquals("changed elsewhere", files.value)
        assertEquals(0, files.writes)
    }

    @Test fun bashStreamsAndReportsExitAndSeparateOutputBudgets() = runTest {
        val output = "start\n" + "a\n".repeat(2100) + "end\n"
        val bash = createBashTool { command, timeout, context, emit ->
            assertEquals("call-1", context.callId)
            assertEquals("example", command)
            assertEquals(0.5, timeout)
            emit(output)
            3
        }
        val updates = mutableListOf<ToolResult>()
        val result = bash.call("""{"command":"example","timeout":0.5}""") { updates.add(it) }
        assertTrue(updates.isNotEmpty())
        assertTrue(result.isError)
        assertContains(result.message().text, "Showing lines 103-2102")
        assertContains(result.message().text, "Command exited with code 3")
        val structured = result.result.fields.getValue("structuredContent").jsonObject
        assertEquals(output, structured.string("output"))
        assertEquals(JsonPrimitive(false), structured["truncated"])
        assertEquals(JsonPrimitive(3), structured["exit_code"])
    }

    @Test fun bashRetainsUtf8BoundariesAcrossCompactions() = runTest {
        val bash = createBashTool { _, _, _, emit ->
            emit("begin")
            repeat(4) { emit("\u754c".repeat(180_000)) }
            emit("end")
            0
        }
        val outcome = bash.call("""{"command":"example"}""")
        val data = outcome.result.fields.getValue("structuredContent").jsonObject
        assertEquals(JsonPrimitive(true), data["truncated"])
        val output = data.text("output")
        assertTrue(output.startsWith("begin") && output.endsWith("end"))
        assertContains(output, "bytes omitted")
        assertFalse('\uFFFD' in output)
        assertTrue(output.utf8Size() <= 1024 * 1024 + 100)
    }

    @Test fun bashRejectsInvalidTimeoutMissingExitAndCancellation() = runTest {
        var calls = 0
        val bash = createBashTool { _, _, _, _ -> calls++; null }
        assertTrue(bash.call("""{"command":"example","timeout":0}""").isError)
        assertEquals(0, calls)
        assertTrue(bash.call("""{"command":"example"}""").isError)
        val aborting = createBashTool { _, _, context, emit ->
            context.signal.abort()
            emit("late")
            0
        }
        val result = aborting.call("""{"command":"example"}""") { fail("late update") }
        assertTrue(result.isError)
        assertContains(result.message().text, "aborted")
        val cancelled = createBashTool { _, _, _, _ -> throw CancellationException("cancelled") }
        assertFailsWith<CancellationException> { cancelled.call("""{"command":"example"}""") }
    }

    @Test fun searchRequestsOneExtraMatchAndPreservesTrailingContext() = runTest {
        val search = object : SearchOperations {
            override suspend fun list(path: String, context: OperationContext) =
                listOf(DirectoryEntry("beta", false), DirectoryEntry("Alpha", true))
            override suspend fun find(path: String, pattern: String, maxResults: Int, context: OperationContext): List<String> {
                assertEquals(2, maxResults)
                return listOf("only")
            }
            override suspend fun grep(path: String, query: GrepQuery, maxResults: Int, context: OperationContext): List<GrepLine> {
                assertEquals(GrepQuery("needle", null, false, true, 1), query)
                return listOf(GrepLine("x", 1, "needle"), GrepLine("x", 2, "another needle"))
            }
        }
        val tools = codingTools(search = search).associateBy { it.name }
        assertEquals(setOf("ls", "grep", "find"), tools.keys)
        assertEquals("Alpha/\nbeta", tools.getValue("ls").call("{}").message().text)
        assertEquals("only", tools.getValue("find").call("""{"pattern":"*","limit":1}""").message().text)
        val grep = tools.getValue("grep").call("""{"pattern":"needle","limit":1,"literal":true,"context":1}""")
        assertContains(grep.message().text, "x:1: needle\nx-2- another needle")
        assertContains(grep.message().text, "1 matches limit reached")
    }
}
