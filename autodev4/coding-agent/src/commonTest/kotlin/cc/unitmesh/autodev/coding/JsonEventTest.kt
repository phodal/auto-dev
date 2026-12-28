package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.AgentEvent
import cc.unitmesh.autodev.ai.AssistantFrame
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ToolCall
import cc.unitmesh.autodev.ai.emptyUsage
import cc.unitmesh.autodev.ai.textBlock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

class JsonEventTest {
    private val model = Model("demo", "local", "test")
    private val usage = buildJsonObject {
        put("input", 3)
        put("output", 5)
        put("cacheRead", 0)
        put("cacheWrite", 0)
        put("totalTokens", 8)
        put("cost", emptyUsage().getValue("cost"))
    }

    private fun assistant(text: String, usage: JsonObject = this.usage) =
        Message.assistant(model, listOf(textBlock(text)), usage = usage)

    private fun update(message: Message, frame: JsonObject) = buildJsonObject {
        put("type", "message_update")
        put("message", message.fields)
        put("assistantMessageEvent", frame)
    }

    private fun frame(type: String, partial: Message, extra: JsonObject = JsonObject(emptyMap())) = buildJsonObject {
        extra.forEach { (key, value) -> put(key, value) }
        put("type", type)
        put("partial", partial.fields)
    }

    private fun JsonObject.bytes() = toString().encodeToByteArray().size

    @Test
    fun passThroughLeavesNonUpdateEventsUnchanged() {
        val start = buildJsonObject { put("type", "agent_start") }
        assertSame(start, toJsonEvent(start))
        val end = buildJsonObject {
            put("type", "message_end")
            put("message", assistant("hello").fields)
        }
        assertSame(end, toJsonEvent(end))
    }

    @Test
    fun messageUpdatesDropSnapshotsAndKeepUsage() {
        val message = assistant("hello")
        val event = update(message, frame("text_delta", message, buildJsonObject {
            put("contentIndex", 0)
            put("delta", "hello")
        }))
        val wire = toJsonEvent(event)
        assertEquals("message_update", (wire["type"] as JsonPrimitive).content)
        assertEquals(usage, wire["usage"])
        assertFalse("message" in wire)
        val assistantEvent = wire["assistantMessageEvent"] as JsonObject
        assertFalse("partial" in assistantEvent)
        assertEquals("text_delta", (assistantEvent["type"] as JsonPrimitive).content)
        assertEquals("hello", (assistantEvent["delta"] as JsonPrimitive).content)
        assertTrue("message" in event)
        assertTrue("partial" in (event["assistantMessageEvent"] as JsonObject))
    }

    @Test
    fun toolCallStartAddsIdAndNameWithoutSnapshots() {
        val call = ToolCall("call_7925", "write", buildJsonObject {
            put("path", "output.txt")
            put("content", "x".repeat(100))
        })
        val message = Message.assistant(model, listOf(call.fields), usage = usage)
        val event = update(message, frame("toolcall_start", message, buildJsonObject { put("contentIndex", 0) }))
        val expected = buildJsonObject {
            put("type", "message_update")
            put("usage", usage)
            putJsonObject("assistantMessageEvent") {
                put("type", "toolcall_start")
                put("contentIndex", 0)
                put("id", "call_7925")
                put("toolName", "write")
            }
        }
        assertEquals(expected, toJsonEvent(event))
        val fromJsNumber = update(message, frame("toolcall_start", message, buildJsonObject { put("contentIndex", 0.0) }))
        val wire = toJsonEvent(fromJsNumber)["assistantMessageEvent"] as JsonObject
        assertEquals("call_7925", (wire["id"] as JsonPrimitive).content)
        assertEquals("write", (wire["toolName"] as JsonPrimitive).content)
        assertFalse("partial" in wire)
    }

    @Test
    fun linearDeltaStreamStaysLinear() {
        fun wireBytes(length: Int): Int {
            var text = ""
            var total = 0
            repeat(length) {
                text += "x"
                val message = assistant(text)
                val event = update(message, frame("text_delta", message, buildJsonObject {
                    put("contentIndex", 0)
                    put("delta", "x")
                }))
                assertTrue("message" in event)
                assertTrue("partial" in (event["assistantMessageEvent"] as JsonObject))
                val wire = toJsonEvent(event)
                assertFalse("message" in wire)
                assertFalse("partial" in (wire["assistantMessageEvent"] as JsonObject))
                total += wire.bytes()
            }
            return total
        }
        val smallBytes = wireBytes(2_000)
        val largeBytes = wireBytes(4_000)
        assertTrue(largeBytes > smallBytes)
        assertTrue(largeBytes.toDouble() / smallBytes < 2.2)
    }

    @Test
    fun agentEventProjectionReusesSharedJson() {
        val message = assistant("hello")
        val event = AgentEvent.MessageUpdate(
            AssistantFrame("text_delta", message, buildJsonObject {
                put("contentIndex", 0)
                put("delta", "hello")
            }),
        )
        val wire = toJsonEvent(event)
        assertEquals(usage, wire["usage"])
        assertFalse("message" in wire)
        assertFalse("partial" in (wire["assistantMessageEvent"] as JsonObject))
        assertEquals("hello", ((wire["assistantMessageEvent"] as JsonObject)["delta"] as JsonPrimitive).content)
    }

    @Test
    fun rejectsNonAssistantUpdatesAndBrokenToolCallStarts() {
        val partial = Message.assistant(model, emptyList())
        val userUpdate = buildJsonObject {
            put("type", "message_update")
            put("message", Message.user("hello").fields)
            put("assistantMessageEvent", frame("text_delta", partial))
        }
        val userError = assertFailsWith<IllegalStateException> { toJsonEvent(userUpdate) }
        assertEquals("message_update message is not an assistant message", userError.message)

        val message = assistant("hello")
        val broken = update(message, frame("toolcall_start", message, buildJsonObject { put("contentIndex", 0) }))
        val toolError = assertFailsWith<IllegalStateException> { toJsonEvent(broken) }
        assertEquals("toolcall_start content at index 0 is not a tool call", toolError.message)
    }

    @Test
    fun keepsAssistantEventsThatHaveNoPartial() {
        val message = assistant("hello")
        val done = buildJsonObject {
            put("type", "done")
            put("reason", "stop")
            put("message", message.fields)
        }
        val wire = toJsonEvent(update(message, done))
        assertEquals(done, wire["assistantMessageEvent"])
        assertEquals(usage, wire["usage"])
        assertFalse("message" in wire)
    }

    @Test
    fun textAndToolFramesKeepDeltaFields() {
        val call = ToolCall("call_1", "write", buildJsonObject { put("path", "a.txt") })
        val message = Message.assistant(model, listOf(textBlock("ab"), call.fields), usage = usage)
        val textEnd = toJsonEvent(update(message, frame("text_end", message, buildJsonObject {
            put("contentIndex", 0)
            put("content", "ab")
        })))
        val textEvent = textEnd["assistantMessageEvent"] as JsonObject
        assertEquals("ab", (textEvent["content"] as JsonPrimitive).content)
        assertFalse("partial" in textEvent)

        val toolEnd = toJsonEvent(update(message, frame("toolcall_end", message, buildJsonObject {
            put("contentIndex", 1)
            put("toolCall", call.fields)
        })))
        val toolEvent = toolEnd["assistantMessageEvent"] as JsonObject
        assertEquals(call.fields, toolEvent["toolCall"])
        assertFalse("partial" in toolEvent)
    }
}
