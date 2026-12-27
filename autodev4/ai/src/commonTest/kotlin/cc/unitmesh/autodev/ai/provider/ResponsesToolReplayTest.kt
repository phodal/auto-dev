package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.test.*

class ResponsesToolReplayTest {
    private fun model(vision: Boolean) = Model(buildJsonObject {
        put("id", "test")
        put("provider", "openai")
        put("api", "openai-responses")
        put("baseUrl", "https://fixture.invalid/v1")
        putJsonArray("input") {
            add("text")
            if (vision) add("image")
        }
        putJsonObject("compat") { put("supportsOpenAIGrammarTools", true) }
    })

    private val vision = model(true)
    private val read = ToolCall("call_a|fc_a", "read", buildJsonObject {})
    private val png = image("image/png", byteArrayOf(0, 1, 2))
    private val webp = image("image/webp", byteArrayOf(-1, 0))

    private fun image(mime: String, bytes: ByteArray) = buildJsonObject {
        put("type", "image")
        put("mimeType", mime)
        put("data", Base64.encode(bytes))
    }

    private fun result(call: ToolCall, vararg parts: JsonObject, error: Boolean = false) = Message(buildJsonObject {
        put("role", "toolResult")
        put("toolCallId", call.id)
        put("toolName", call.name)
        put("content", JsonArray(parts.toList()))
        put("isError", error)
    })

    private fun input(target: Model, vararg messages: Message): List<JsonObject> {
        val request = ModelRequest(target, messages.toList(), AbortSignal())
        return Json.parseToJsonElement(ResponsesRequest(request).http().body).jsonObject.objects("input")
    }

    @Test
    fun mixedResultsStayWithTheirCallsEvenWhenAnErrorFinishesFirst() {
        val schema = Json.parseToJsonElement(
            """{"type":"object","required":["code"],"properties":{"code":{"type":"string"}}}"""
        ).jsonObject
        val grammar = Json.parseToJsonElement("""{"type":"grammar","variants":{"openai_regex":"[a-z]+"}}""")
        val system = Transcript.initial(null, listOf(ToolDeclaration("draw", "Draw", schema, grammar)))!!
        val draw = ToolCall("call_b|ctc_b", "draw", buildJsonObject { put("code", "circle") })
        val assistant = Message.assistant(vision, listOf(read.fields, draw.fields), StopReason.TOOL_USE)
        val items = input(
            vision, system, Message.user("Compare"), assistant,
            result(draw, textBlock(" \r\n\t"), webp, error = true),
            result(read, png, textBlock(" first"), webp, textBlock("last ")),
        )
        assertEquals(
            listOf("user", "function_call", "custom_tool_call", "custom_tool_call_output", "function_call_output"),
            items.map { it.string("type") ?: it.string("role") },
        )
        assertEquals(listOf("call_a", "call_b", "call_b", "call_a"), items.drop(1).map { it.string("call_id") })
        assertEquals("circle", items[2].string("input"))
        val image = buildJsonObject {
            put("type", "input_image")
            put("detail", "auto")
            put("image_url", "data:image/webp;base64,/wA=")
        }
        assertEquals(JsonArray(listOf(image)), items[3]["output"])
        assertEquals(buildJsonArray {
            addJsonObject { put("type", "input_text"); put("text", " first\nlast ") }
            addJsonObject {
                put("type", "input_image")
                put("detail", "auto")
                put("image_url", "data:image/png;base64,AAEC")
            }
            add(image)
        }, items[4]["output"])
    }

    @Test
    fun textOnlyReplayCollapsesImageRunsAndKeepsTheOriginalForVisionReplay() {
        val foreign = Model("other", "other", "other-api")
        val call = ToolCall("call/a|foreign", "read", buildJsonObject {})
        val assistant = Message.assistant(foreign, listOf(call.fields), StopReason.TOOL_USE)
        val output = result(call, png, webp, textBlock("between"), png)
        val items = input(model(false), assistant, output)
        assertEquals(listOf("call_a", "call_a"), items.map { it.string("call_id") })
        val note = "(tool image omitted: model does not support images)"
        assertEquals(JsonPrimitive("$note\nbetween\n$note"), items.last()["output"])
        val replay = input(vision, assistant, output).last().objects("output")
        assertEquals(listOf("input_text", "input_image", "input_image", "input_image"), replay.map { it.string("type") })
    }

    @Test
    fun blankTextUsesThePlaceholderOnlyWithoutImages() {
        val assistant = Message.assistant(vision, listOf(read.fields), StopReason.TOOL_USE)
        for (blank in listOf(null, "", " \r\n\t", "\uFEFF\u00A0")) {
            val text = listOfNotNull(blank?.let(::textBlock)).toTypedArray()
            val empty = input(vision, assistant, result(read, *text)).last()
            assertEquals(JsonPrimitive("(no tool output)"), empty["output"])
            val withImage = input(vision, assistant, result(read, *text, png)).last()
            assertEquals("input_image", withImage.objects("output").single().string("type"))
        }
        val separator = result(read, textBlock("\u001C"))
        assertEquals(JsonPrimitive("\u001C"), input(vision, assistant, separator).last()["output"])
    }

    @Test
    fun determinesTextPresenceBeforeRemovingUnpairedSurrogates() {
        val assistant = Message.assistant(vision, listOf(read.fields), StopReason.TOOL_USE)
        val malformed = textBlock(Char(0xD800).toString())
        assertEquals(JsonPrimitive(""), input(vision, assistant, result(read, malformed)).last()["output"])
        val parts = input(vision, assistant, result(read, malformed, png)).last().objects("output")
        assertEquals(listOf("input_text", "input_image"), parts.map { it.string("type") })
        assertEquals("", parts.first().string("text"))
    }
}
