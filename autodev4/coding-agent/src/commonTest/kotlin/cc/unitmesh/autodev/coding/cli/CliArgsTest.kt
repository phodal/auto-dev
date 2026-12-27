package cc.unitmesh.autodev.coding.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class CliArgsTest {
    @Test
    fun preservesPositionalArgumentsAndExtensionValues() {
        val result = parseArgs(listOf(
            "-p", "---\nprompt", "@before.md", "--dry-run", "--format=key=value",
            "--target", "local", "--", "-literal", "@after.md", "--no-session",
        ))

        assertEquals(JsonPrimitive(true), result.options["print"])
        assertNull(result.options["noSession"])
        assertEquals(listOf("---\nprompt", "-literal", "--no-session"), result.messages)
        assertEquals(listOf("before.md", "after.md"), result.fileArgs)
        assertEquals(mapOf(
            "dry-run" to JsonPrimitive(true),
            "format" to JsonPrimitive("key=value"),
            "target" to JsonPrimitive("local"),
        ), result.unknownFlags)
    }

    @Test
    fun recordsRestrictionsAsTypedAndAccumulatesResources() {
        val result = parseArgs(listOf(
            "-t", "+read, -write", "-e", "./one.ts", "--extension", "./two.ts",
            "--model", "example/model", "-na", "--models", "one,, two", "--no-mcp",
        ))

        assertEquals(listOf(
            "-t", "+read, -write", "-e", "./one.ts", "--extension", "./two.ts",
            "-na", "--models", "one,, two", "--no-mcp",
        ), result.resumeFlags)
        assertEquals(JsonArray(listOf(JsonPrimitive("+read"), JsonPrimitive("-write"))), result.options["tools"])
        assertEquals(JsonArray(listOf(JsonPrimitive("./one.ts"), JsonPrimitive("./two.ts"))), result.options["extensions"])
        assertEquals(JsonPrimitive(false), result.options["projectTrustOverride"])
        assertTrue(result.diagnostics.isEmpty())
    }

    @Test
    fun reportsInvalidValuesAndKeepsPriorValidOptions() {
        val result = parseArgs(listOf(
            "--mode", "rpc", "--mode", "invalid", "--mode", "--offline",
            "--thinking", "wrong", "-t", "read,+write", "-t", "+read*", "--use-theme", "-h", "-n",
        ))

        assertEquals(JsonPrimitive("rpc"), result.options["mode"])
        assertEquals(JsonPrimitive(true), result.options["offline"])
        assertEquals(JsonPrimitive(true), result.options["help"])
        assertNull(result.options["tools"])
        assertEquals(listOf(
            CliDiagnostic("error", "Invalid mode \"invalid\". Valid values: text, json, rpc"),
            CliDiagnostic("error", "--mode requires text, json, or rpc"),
            CliDiagnostic("warning", "Invalid thinking level \"wrong\". Valid values: off, minimal, low, medium, high, xhigh, max"),
            CliDiagnostic("error", "-t: tool names cannot be mixed with +name or -name entries"),
            CliDiagnostic("error", "-t: +name and -name entries take exact tool names, not patterns: +read*"),
            CliDiagnostic("error", "--use-theme requires a theme name"),
            CliDiagnostic("error", "--name requires a value"),
        ), result.diagnostics)
    }

    @Test
    fun composesHostInputsAndReturnsTheMessageTail() {
        val messages = listOf("first", "follow-up")
        val image = JsonObject(mapOf("type" to JsonPrimitive("image"), "data" to JsonPrimitive("AA==")))
        val result = buildInitialMessage(messages, "file\n", listOf(image), "stdin\n")

        assertEquals("stdin\nfile\nfirst", result.initialMessage)
        assertEquals(listOf(image), result.initialImages)
        assertEquals(listOf("follow-up"), result.remainingMessages)
        assertEquals(listOf("first", "follow-up"), messages)
    }

    @Test
    fun distinguishesEmptySuppliedInputFromMissingInput() {
        assertNull(buildInitialMessage(emptyList(), fileText = "").initialMessage)
        assertNull(buildInitialMessage(emptyList(), fileImages = emptyList()).initialImages)
        assertEquals("", buildInitialMessage(emptyList(), stdinContent = "").initialMessage)
        assertEquals("", buildInitialMessage(listOf("")).initialMessage)
        assertEquals("title", normalizeSessionName("\uFEFF title\r\n"))
        assertNull(normalizeSessionName("\u00A0\t"))
    }
}
