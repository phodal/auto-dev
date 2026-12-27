package cc.unitmesh.autodev.ai.projection

import cc.unitmesh.autodev.ai.*
import kotlinx.serialization.json.*
import kotlin.test.*

class TransformMessagesTest {
    private val target = Model("current", "host", "chat")
    private val source = Model("previous", "host", "responses")
    private val system = Message(buildJsonObject { put("role", "system"); put("content", "update") })
    private val image = buildJsonObject { put("type", "image"); put("data", "AA=="); put("mimeType", "image/png") }

    private fun call(id: String) = ToolCall(id, "write", buildJsonObject { put("path", "file") }).fields
    private fun result(id: String, vararg blocks: JsonObject, error: Boolean = false) = Message(buildJsonObject {
        put("role", "toolResult")
        put("toolCallId", id)
        put("toolName", "write")
        put("content", JsonArray(blocks.toList()))
        put("isError", error)
        put("details", "retained")
    })

    @Test
    fun onlyExactModelReplaysSignaturesAndNonemptyThinking() {
        val blank = buildJsonObject { put("type", "thinking"); put("thinking", "  ") }
        val signed = JsonObject(blank + ("thinkingSignature" to JsonPrimitive("opaque")))
        val redacted = JsonObject(blank + ("redacted" to JsonPrimitive(true)))
        val readable = buildJsonObject { put("type", "thinking"); put("thinking", "internal") }
        val text = JsonObject(textBlock("visible") + ("textSignature" to JsonPrimitive("signature")))
        val tool = JsonObject(call("x") + ("thoughtSignature" to JsonPrimitive("encrypted")))
        val blocks = listOf(blank, signed, redacted, readable, text, tool)
        val models = listOf(target, Model("other", "host", "chat"), Model("current", "other", "chat"),
            Model("current", "host", "other"), target)
        val history = models.flatMap { listOf(Message.assistant(it, blocks, StopReason.TOOL_USE), result("x")) }
        val projected = transformMessages(history, target)
        val replies = projected.filter { it.role == "assistant" }
        assertEquals(models.size, replies.size)
        for ((index, model) in models.withIndex()) {
            val expected = if (model == target) blocks.drop(1) else listOf(textBlock("visible"), call("x"))
            assertEquals(JsonArray(expected), replies[index].content)
            assertEquals(JsonArray(blocks), history[2 * index].content)
        }
    }

    @Test
    fun holdsUpdatesAcrossResultsAndClosesOnlyUnansweredCalls() {
        val assistant = Message.assistant(source, listOf(call("a|1"), call("a|2")), StopReason.TOOL_USE)
        val real = result("a|2", textBlock("done"))
        val next = Message.user("continue")
        val projected = transformMessages(listOf(assistant, system, real, next), target) { id, model, origin ->
            assertEquals(target, model)
            assertEquals(assistant, origin)
            id.replace('|', '_')
        }
        assertEquals(listOf("assistant", "toolResult", "toolResult", "system", "user"), projected.map { it.role })
        assertEquals(listOf("a_1", "a_2"), projected.first().calls.map { it.id })
        assertEquals("a_2", projected[1].fields.string("toolCallId"))
        assertEquals("retained", projected[1].fields.string("details"))
        assertEquals("done", projected[1].text)
        val missing = projected[2]
        assertEquals("a_1", missing.fields.string("toolCallId"))
        assertEquals("write", missing.fields.string("toolName"))
        assertEquals(JsonPrimitive(true), missing.fields["isError"])
        assertEquals("No result provided", missing.text)
        assertTrue(missing.calls.isEmpty())
        assertEquals(listOf(system, next), projected.takeLast(2))
        assertEquals("a|2", real.fields.string("toolCallId"))
        assertEquals("a|1", assistant.calls.first().id)
    }

    @Test
    fun remapsTrailingCallsWithoutChangingReusedLocalIds() {
        val calls = listOf(call("shared|id"))
        val imported = Message.assistant(source, calls, StopReason.TOOL_USE)
        val local = Message.assistant(target, calls, StopReason.TOOL_USE)
        val real = result("shared|id", textBlock("done"))
        val projected = transformMessages(listOf(imported, local, real, imported), target) { id, _, origin ->
            assertEquals(imported, origin)
            id.replace('|', '_')
        }
        assertEquals(listOf("shared_id", "shared|id", "shared_id"), projected.mapNotNull { it.fields.string("toolCallId") })
        assertEquals(real, projected[3])
        assertEquals(JsonPrimitive(true), projected.last().fields["isError"])
    }

    @Test
    fun closesBeforeSkippedTurnsAndAtEndWithoutReplayingPartialCalls() {
        val first = Message.assistant(target, listOf(call("first")), StopReason.TOOL_USE)
        val last = Message.assistant(target, listOf(call("last")), StopReason.LENGTH)
        val failed = Message.assistant(source, listOf(call("failed")), StopReason.ERROR)
        val cancelled = Message.assistant(source, listOf(call("cancelled")), StopReason.ABORTED)
        val projected = transformMessages(listOf(first, system, failed, cancelled, last), target)
        assertEquals(listOf("assistant", "toolResult", "system", "assistant", "toolResult"), projected.map { it.role })
        assertEquals(listOf("first", "last"), projected.mapNotNull { it.fields.string("toolCallId") })
        assertEquals(listOf(first, last), projected.filter { it.role == "assistant" })
        assertEquals(projected, transformMessages(projected, target))
    }

    @Test
    fun normalizesAbsentContentAndReplacesEachImageRunOnce() {
        val empty = listOf(
            Message(buildJsonObject { put("role", "user"); put("content", JsonNull) }),
            Message(buildJsonObject { put("role", "assistant"); put("content", JsonNull) }),
            Message(JsonObject(result("x").fields - "content")),
        )
        assertEquals(List(3) { JsonArray(emptyList()) }, transformMessages(empty, target).map { it.fields["content"] })

        val user = Message.user("look", listOf(image, image))
        val tool = result("x", image, image, textBlock("next"), image, error = true)
        val history = listOf(user, tool)
        val vision = Model(JsonObject(target.fields + ("input" to JsonArray(listOf(JsonPrimitive("image"))))))
        assertEquals(history, transformMessages(history, vision))
        val projected = transformMessages(history, target)
        val note = "(tool image omitted: model does not support images)"
        assertEquals("look\n(image omitted: model does not support images)", projected.first().text)
        assertEquals("$note\nnext\n$note", projected.last().text)
        val split = assertNotNull(splitErrorToolResultImages(tool))
        assertEquals("Images from the error result of tool call x (write):", split.caption)
        assertEquals(listOf(image, image, image), split.images)
        val marker = textBlock("(image attached after the tool results)")
        assertEquals(listOf(marker, textBlock("next"), marker), split.content)
        assertNull(splitErrorToolResultImages(result("x", image)))
        assertNull(splitErrorToolResultImages(projected.last()))
    }
}
