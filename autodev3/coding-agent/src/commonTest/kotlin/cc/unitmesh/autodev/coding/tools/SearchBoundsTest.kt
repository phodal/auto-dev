package cc.unitmesh.autodev.coding.tools

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.ai.AbortSignal
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class SearchBoundsTest {
    private suspend fun AgentTool.call(args: String) =
        execute("call-1", Json.parseToJsonElement(args).jsonObject, AbortSignal()) {}

    private fun text(result: cc.unitmesh.autodev.agent.ToolResult) =
        result.content[0]!!.jsonObject.getValue("text").jsonPrimitive.content

    private fun details(result: cc.unitmesh.autodev.agent.ToolResult) =
        result.fields["details"]?.jsonObject

    @Test fun boundedLinesKeepFullTotalsPastTheByteCap() {
        val rows = List(200) { "match ${"x".repeat(400)}" }
        val expected = truncateHead(rows.joinToString("\n"), maxLines = Int.MAX_VALUE)
        val output = BoundedLines()
        for (row in rows) output.add(row)
        val cut = output.truncation()
        assertTrue(output.storedCount < output.totalLines)
        assertEquals(expected.content, cut.content)
        assertEquals(expected.totalLines, cut.totalLines)
        assertEquals(expected.totalBytes, cut.totalBytes)
        assertEquals(expected.outputLines, cut.outputLines)
        assertTrue(cut.truncated)
    }

    @Test fun findReportsFullTotalsPastTheByteCap() = runTest {
        val names = List(300) { index -> "${index.toString().padStart(3, '0')}${"x".repeat(193)}.txt" }
        val search = object : SearchOperations {
            override suspend fun list(path: String, context: OperationContext) = emptyList<DirectoryEntry>()
            override suspend fun find(path: String, pattern: String, maxResults: Int, context: OperationContext) =
                names.take(maxResults)
            override suspend fun grep(path: String, query: GrepQuery, maxResults: Int, context: OperationContext) =
                emptyList<GrepLine>()
        }
        val result = createFindTool(search).call("""{"pattern":"*.txt"}""")
        val expected = truncateHead(names.joinToString("\n"), maxLines = Int.MAX_VALUE)
        val truncation = details(result)!!.getValue("truncation").jsonObject
        assertEquals(expected.totalLines, truncation.getValue("totalLines").jsonPrimitive.int)
        assertEquals(expected.totalBytes, truncation.getValue("totalBytes").jsonPrimitive.int)
        assertEquals(expected.outputLines, truncation.getValue("outputLines").jsonPrimitive.int)
        assertTrue(text(result).endsWith("[50.0KB limit reached]"))
        assertNull(details(result)!!["resultLimitReached"])
    }

    @Test fun grepKeepsTrailingContextAndCountsPastTheByteCap() = runTest {
        val search = object : SearchOperations {
            override suspend fun list(path: String, context: OperationContext) = emptyList<DirectoryEntry>()
            override suspend fun find(path: String, pattern: String, maxResults: Int, context: OperationContext) =
                emptyList<String>()
            override suspend fun grep(path: String, query: GrepQuery, maxResults: Int, context: OperationContext) =
                listOf(
                    GrepLine("huge-limit.txt", 1, "a", false),
                    GrepLine("huge-limit.txt", 2, "needle"),
                    GrepLine("huge-limit.txt", 3, "b", false),
                    GrepLine("huge-limit.txt", 4, "needle2"),
                    GrepLine("huge-limit.txt", 5, "c", false),
                    GrepLine("huge-limit.txt", 6, "tail", false)
                )
        }
        val huge = createGrepTool(search).call("""{"pattern":"needle","limit":1,"context":1e30}""")
        assertEquals(
            listOf(
                "huge-limit.txt-1- a",
                "huge-limit.txt:2: needle",
                "huge-limit.txt-3- b",
                "huge-limit.txt-4- needle2",
                "huge-limit.txt-5- c",
                "huge-limit.txt-6- tail"
            ).joinToString("\n") + "\n\n[1 matches limit reached. Use limit=2 for more, or refine pattern]",
            text(huge)
        )

        val wide = object : SearchOperations {
            override suspend fun list(path: String, context: OperationContext) = emptyList<DirectoryEntry>()
            override suspend fun find(path: String, pattern: String, maxResults: Int, context: OperationContext) =
                emptyList<String>()
            override suspend fun grep(path: String, query: GrepQuery, maxResults: Int, context: OperationContext) =
                List(180) { index ->
                    val text = if (index == 0) "needle ${"y".repeat(400)}" else "line-$index-${"y".repeat(400)}"
                    GrepLine("wide-context.txt", index + 1, text, index == 0)
                }
        }
        val capped = createGrepTool(wide).call("""{"pattern":"needle","context":1e30,"limit":100}""")
        val truncation = details(capped)!!.getValue("truncation").jsonObject
        assertEquals(180, truncation.getValue("totalLines").jsonPrimitive.int)
        assertTrue(truncation.getValue("outputLines").jsonPrimitive.int < 180)
        assertTrue(text(capped).contains("50.0KB limit reached"))
    }
}
