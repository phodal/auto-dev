package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class ToolArgumentsRawTest {
    private val model = Model("test", "local", "fixture")
    private val schema = Json.parseToJsonElement(
        """{"type":"object","properties":{"value":{"type":"string"}},"required":["value"]}"""
    ).jsonObject
    private val declaration = ToolDeclaration("echo", "echo", schema)
    private fun use(call: ToolCall) = Message.assistant(model, listOf(call.fields), StopReason.TOOL_USE)
    private fun call(arguments: JsonElement? = JsonObject(emptyMap()), error: String? = null) = ToolCall(buildJsonObject {
        put("type", "toolCall")
        put("id", "t")
        put("name", "echo")
        if (arguments != null) put("arguments", arguments)
        if (error != null) put("argumentsError", error)
    })
    private fun echo(prepare: ((JsonElement) -> JsonObject)? = null, run: () -> Unit = {}) =
        if (prepare == null) AgentTool(declaration) { _, args, _, _ ->
            run()
            ToolResult.text(args.getValue("value").jsonPrimitive.content)
        } else AgentTool(declaration, prepareArguments = prepare) { _, args, _, _ ->
            run()
            ToolResult.text(args.getValue("value").jsonPrimitive.content)
        }

    @Test fun nonObjectArgumentsReportSchemaErrorsInsteadOfPrepareFailures() = runTest {
        var ran = false
        val tool = echo { ran = true }
        val cases = listOf(
            JsonPrimitive("nope") to "string",
            JsonArray(listOf(JsonPrimitive("nope"))) to "array",
            JsonNull to "null",
            JsonPrimitive(7) to "integer",
            JsonPrimitive(true) to "boolean",
            null to "undefined",
        )
        for ((arguments, kind) in cases) {
            val raw = call(arguments)
            val outcome = runToolCall(raw, use(raw), AgentContext(tools = listOf(tool)))
            assertTrue(outcome.isError, kind)
            assertNull(outcome.durationMs, kind)
            assertContains(outcome.message().text, "root: expected object, got $kind")
            assertFalse(outcome.message().text.contains("Expected object arguments"), kind)
        }
        assertFalse(ran)
        val text = call(JsonPrimitive("nope"))
        assertEquals(
            "Validation failed for tool \"echo\":\n  - root: expected object, got string\n\nReceived arguments:\n\"nope\"",
            runToolCall(text, use(text), AgentContext(tools = listOf(tool))).message().text
        )
    }

    @Test fun argumentsErrorWinsAfterPrepareAndDoesNotSkipTheHook() = runTest {
        val seen = mutableListOf<JsonElement>()
        var ran = false
        val tool = echo({ raw ->
            seen.add(raw)
            buildJsonObject { put("value", "fixed") }
        }) { ran = true }
        val damaged = call(JsonPrimitive("nope"), "broken json")
        val rejected = runToolCall(damaged, use(damaged), AgentContext(tools = listOf(tool)))
        assertEquals(listOf<JsonElement>(JsonPrimitive("nope")), seen)
        assertTrue(rejected.isError)
        assertNull(rejected.durationMs)
        assertEquals("Invalid arguments for tool \"echo\": broken json", rejected.message().text)
        assertFalse(ran)

        val plain = echo { ran = true }
        val raw = call(JsonPrimitive("nope"), "broken json")
        val outcome = runToolCall(raw, use(raw), AgentContext(tools = listOf(plain)))
        assertEquals("Invalid arguments for tool \"echo\": broken json", outcome.message().text)
        assertFalse(ran)
    }

    @Test fun prepareArgumentsStillNormalizesNonObjectsAndSchemaSeesReturnedValues() = runTest {
        val tool = echo({ raw ->
            buildJsonObject { put("value", raw.jsonPrimitive.contentOrNull ?: "7") }
        })
        val raw = call(JsonPrimitive("7"))
        val outcome = runToolCall(raw, use(raw), AgentContext(tools = listOf(tool)))
        assertFalse(outcome.isError)
        assertEquals("7", outcome.message().text)
        assertEquals(JsonPrimitive("7"), outcome.call.fields["arguments"])

        val seen = mutableListOf<JsonElement>()
        val passthrough = AgentTool(
            declaration,
            prepareArguments = { value -> seen.add(value); value },
        ) { _, _, _, _ -> error("Must not execute") }
        val bad = call(JsonPrimitive("nope"))
        val rejected = runToolCall(bad, use(bad), AgentContext(tools = listOf(passthrough)))
        assertEquals(listOf<JsonElement>(JsonPrimitive("nope")), seen)
        assertTrue(rejected.isError)
        assertContains(rejected.message().text, "root: expected object, got string")
        assertContains(rejected.message().text, "Received arguments:\n\"nope\"")
    }

    @Test fun prepareFailuresSurfaceBeforeArgumentsError() = runTest {
        val tool = echo({ error("prepare failed") })
        val raw = call(JsonPrimitive("nope"), "broken json")
        val outcome = runToolCall(raw, use(raw), AgentContext(tools = listOf(tool)))
        assertEquals("prepare failed", outcome.message().text)
        assertNull(outcome.durationMs)
    }
}
