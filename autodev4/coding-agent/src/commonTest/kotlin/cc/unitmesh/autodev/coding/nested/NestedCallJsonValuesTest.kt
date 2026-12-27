@file:OptIn(ExperimentalSerializationApi::class)

package cc.unitmesh.autodev.coding.nested

import cc.unitmesh.autodev.agent.AgentContext
import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ToolCall
import cc.unitmesh.autodev.ai.ToolDeclaration
import cc.unitmesh.autodev.ai.string
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NestedCallJsonValuesTest {
    private val assistant = Message.assistant(Model("test", "local", "test"), emptyList())
    private val undefined = JsonUnquotedLiteral("undefined")
    private val nan = JsonUnquotedLiteral("NaN")
    private val bigint = JsonUnquotedLiteral("1n")

    private fun runner(tool: AgentTool) = NestedToolCallRunner(AgentNestedToolCallHost(
        context = { AgentContext(listOf(assistant), listOf(tool)) }
    ))

    private fun callsOf(snapshot: JsonObject) = (snapshot.getValue("calls") as JsonArray).map { it.jsonObject }

    private fun assertSerializable(value: JsonElement) {
        val encoded = value.toString()
        assertEquals(value, Json.parseToJsonElement(encoded))
        when (value) {
            is JsonObject -> value.values.forEach(::assertSerializable)
            is JsonArray -> value.forEach(::assertSerializable)
            is JsonPrimitive -> if (!value.isString) {
                assertFalse(value.content in setOf("undefined", "NaN", "Infinity", "-Infinity", "function", "symbol"))
                assertFalse(Regex("-?(?:0|[1-9][0-9]*)n").matches(value.content))
            }
            else -> Unit
        }
    }

    @Test fun recorderKeepsASerializableIsolatedCopyOfHostLiterals() {
        val recorder = NestedCallRecorder()
        val live = mutableMapOf<String, JsonElement>(
            "n" to JsonPrimitive(1),
            "extra" to undefined,
            "missing" to nan,
            "big" to bigint
        )
        val started = recorder.start(ToolCall("a", "t", JsonObject(live)))
        live.clear()
        recorder.finish(started, false, "")
        val snapshot = assertNotNull(recorder.snapshot())
        assertSerializable(snapshot)
        val args = callsOf(snapshot).single().getValue("arguments").jsonObject
        assertEquals(JsonPrimitive(1), args["n"])
        assertFalse("extra" in args)
        assertEquals(JsonNull, args["missing"])
        assertEquals(JsonPrimitive(1), args["big"])
        assertEquals(JsonPrimitive(true), snapshot["complete"])
    }

    @Test fun nestedExecutionSeesHostLiteralsBeforeValidationAndRecordsJson() = runTest {
        val schema = Json.parseToJsonElement(
            """{"type":"object","properties":{"n":{},"extra":{},"big":{}},"additionalProperties":true}"""
        ).jsonObject
        var prepared: JsonObject? = null
        val tool = AgentTool(ToolDeclaration("echo", "", schema), prepareArguments = { raw ->
            prepared = raw as JsonObject
            raw
        }) { _, _, _, _ -> ToolResult.text("ok") }
        val calls = runner(tool)
        val args = buildJsonObject {
            put("n", 1)
            put("extra", undefined)
            put("big", bigint)
        }
        val outcome = calls.execute("root", "echo", args)
        val seen = assertNotNull(prepared)
        assertEquals(JsonPrimitive(1), seen["n"])
        assertEquals(undefined, seen["extra"])
        assertEquals(bigint, seen["big"])
        assertEquals(args, outcome.call.fields["arguments"])
        assertFalse(outcome.isError)
        val snapshot = assertNotNull(calls.takeRecord("root")?.calls)
        assertSerializable(snapshot)
        val stored = callsOf(snapshot).single().getValue("arguments").jsonObject
        assertEquals(JsonPrimitive(1), stored["n"])
        assertFalse("extra" in stored)
        assertEquals(JsonPrimitive(1), stored["big"])
        assertEquals("ok", callsOf(snapshot).single().string("status"))
    }

    @Test fun invalidNumericLiteralsStillReachValidation() = runTest {
        val schema = Json.parseToJsonElement(
            """{"type":"object","required":["n"],"properties":{"n":{"type":"integer"}}}"""
        ).jsonObject
        var ran = 0
        var prepared: JsonObject? = null
        val tool = AgentTool(ToolDeclaration("write", "", schema), prepareArguments = { raw ->
            prepared = raw as JsonObject
            raw
        }) { _, _, _, _ ->
            ran += 1
            ToolResult.text("ok")
        }
        val calls = runner(tool)
        val outcome = calls.execute("root", "write", buildJsonObject { put("n", nan) })
        assertEquals(nan, assertNotNull(prepared)["n"])
        assertTrue(outcome.isError)
        assertEquals(0, ran)
        val stored = callsOf(assertNotNull(calls.takeRecord("root")?.calls)).single()
        assertSerializable(stored)
        assertEquals(JsonNull, stored.getValue("arguments").jsonObject["n"])
        assertEquals("error", stored.string("status"))
    }
}
