package cc.unitmesh.autodev.ai.streamjson

import kotlinx.serialization.json.*
import kotlin.test.*

class StreamingJsonTest {
    private fun json(text: String) = Json.parseToJsonElement(text)

    @Test
    fun pendingScalarsAreVisibleButChangesWaitForDelimiters() {
        val parser = StreamingJsonParser()
        assertNull(parser.snapshot())
        assertTrue(parser.append("-2.").isEmpty())
        assertNull(parser.snapshot())
        assertTrue(parser.append("5e-").isEmpty())
        assertEquals(JsonPrimitive(-2.5), parser.snapshot())
        assertTrue(parser.append("2").isEmpty())
        assertEquals(-0.025, parser.snapshot()!!.jsonPrimitive.double)
        val change = assertIs<JsonChange.Set>(parser.append(" ").single())
        assertEquals(emptyList(), change.path)
        assertEquals("-2.5e-2", change.value.jsonPrimitive.content)
        assertTrue(parser.append("false").isEmpty())

        for ((prefix, expected) in listOf("t" to JsonPrimitive(true), "fa" to JsonPrimitive(false), "nu" to JsonNull)) {
            val scalar = StreamingJsonParser()
            assertTrue(scalar.append(prefix).isEmpty())
            assertEquals(expected, scalar.snapshot())
        }
        assertEquals(json("{}"), parseStreamingJson("nu"))
        assertEquals(JsonNull, parseStreamingJson("null"))
        assertEquals(json("[1,[null,false]]"), parseStreamingJson("[1,[null,fa"))
    }

    @Test
    fun changesDistinguishArrayIndicesFromKeysAndCoalesceEscapes() {
        val parser = StreamingJsonParser()
        val key = JsonPrimitive("0")
        val path = listOf(JsonPrimitive(0), key)
        assertEquals(
            listOf(
                JsonChange.Set(emptyList(), json("[]")),
                JsonChange.Set(path.take(1), json("{}")),
                JsonChange.Set(path, JsonPrimitive("a")),
            ),
            parser.append("[{\"0\":\"a\\"),
        )
        val first = parser.snapshot()
        assertTrue(parser.append("u00").isEmpty())
        assertSame(first, parser.snapshot())
        assertEquals(
            listOf(JsonChange.Append(path, "!\n\\d")),
            parser.append("21\\n\\d\"},n"),
        )
        assertEquals(json("""[{"0":"a!\n\\d"},null]"""), parser.snapshot())
        assertEquals(
            listOf(JsonChange.Set(listOf(JsonPrimitive(1)), JsonNull)),
            parser.append("ull]"),
        )
        assertEquals(json("""[{"0":"a"}]"""), first)
    }

    @Test
    fun repairsStringsAndPreservesKeysAcrossEverySplit() {
        val raw = "{\"__proto__\":1,\"constructor\":{\"a\\u0021\":\"\\ud83d\\ude00\\url\n\\u12\"},\"__proto__\":2}"
        val expected = json("""{"__proto__":2,"constructor":{"a!":"\ud83d\ude00\\url\n\\u12"}}""").jsonObject
        for (split in 0..raw.length) {
            val parser = StreamingJsonParser()
            parser.append(raw.take(split))
            parser.snapshot()
            parser.append(raw.drop(split))
            val value = parser.snapshot()!!.jsonObject
            assertEquals(expected, value, "Split $split")
            assertEquals(expected.keys.toList(), value.keys.toList())
        }
        assertEquals(ToolCallArguments(expected), parseToolCallArguments(raw))
    }

    @Test
    fun ignoresInvalidPositionsAndRecoversAtTheNextMember() {
        val parser = StreamingJsonParser()
        parser.append("""{"a" 1 "b":"ok""")
        val before = parser.snapshot()
        assertEquals(json("""{"a":1,"b":"ok"}"""), before)
        assertTrue(parser.append("\"").isEmpty())
        assertSame(before, parser.snapshot())
        assertTrue(parser.append("""[1,2], "bad":01, "unknown":NaN,""").isEmpty())
        parser.append(""""items":[true false,,null]} trailing""")
        assertEquals(json("""{"a":1,"b":"ok","items":[true,false,null]}"""), parser.snapshot())
    }

    @Test
    fun tolerantPreviewDoesNotAuthorizeMalformedArguments() {
        val stream = ToolCallArgumentsStream()
        val prefix = "{\"ok\":true,\"items\":[{\"text\":\"abc  "
        assertEquals(json("""{"ok":true,"items":[{"text":"abc  "}]}"""), stream.append(prefix))
        assertTrue(stream.finish().arguments.isEmpty())
        stream.append("\"}]}")
        assertNull(stream.finish().argumentsError)
        val bad = listOf(
            prefix, """{"n":.5}""", """{"v":01}""", """{"n":1e+}""", """{"x":unknown}""",
            """{"a" 1}""", """{"a":1 "b":2}""", """{"a":[1,]}""", """{"a":[1}}""",
            """{"a":true} []""", """{"a":false,}""", "[1]", "null", "true", "42",
        )
        for (raw in bad) {
            val result = parseToolCallArguments(raw)
            assertTrue(result.arguments.isEmpty(), raw)
            assertTrue(assertNotNull(result.argumentsError).endsWith("\n\nReceived arguments:\n$raw"))
        }
        assertEquals(ToolCallArguments(JsonObject(emptyMap())), parseToolCallArguments(" \n"))
    }

    @Test
    fun replaceCanExtendOrDiscardThePreviousStream() {
        val stream = ToolCallArgumentsStream()
        val first = stream.append("{\"name\":\"a")
        assertSame(first, stream.append(""))
        val complete = stream.replace("""{"name":"abc"}""")
        assertEquals("bc\"}", complete.delta)
        assertEquals(complete.arguments, stream.finish().arguments)
        assertEquals("", stream.replace(stream.text).delta)
        val reset = stream.replace("[1")
        assertNull(reset.delta)
        assertTrue(reset.arguments.isEmpty())
        assertEquals("[1", stream.text)
        assertEquals("]", stream.replace("[1]").delta)
        assertEquals("Tool arguments must be a JSON object\n\nReceived arguments:\n[1]", stream.finish().argumentsError)
        assertEquals(json("""{"name":"a"}"""), first)
    }

    @Test
    fun largeOpenArraySharesClosedChildrenAndCatchesUpOnClose() {
        val stream = ToolCallArgumentsStream()
        val initial = stream.append("""{"meta":{"id":1},"items":[""")
        var shown = 0
        repeat(2000) { i ->
            val partial = stream.append("$i,")
            assertSame(initial["meta"], partial["meta"])
            val count = partial.getValue("items").jsonArray.size
            assertTrue(count in shown..(i + 1))
            shown = count
        }
        val final = stream.append("2000]}")
        assertEquals(2001, final.getValue("items").jsonArray.size)
        assertTrue(initial.getValue("items").jsonArray.isEmpty())
        assertEquals(final, stream.finish().arguments)
    }

    @Test
    fun deepChangesStayBoundedAndTheTreeIsBuiltIteratively() {
        val parser = StreamingJsonParser()
        val depth = 4096
        val changes = parser.append("[".repeat(depth) + "1" + "]".repeat(depth))
        assertTrue(changes.all { it.path.size <= 32 })
        val last = assertIs<JsonChange.Set>(changes.last())
        assertEquals(32, last.path.size)
        var cursor = assertNotNull(parser.snapshot())
        repeat(depth) { level ->
            if (level == 32) assertSame(last.value, cursor)
            cursor = cursor.jsonArray.single()
        }
        assertEquals(JsonPrimitive(1), cursor)
    }
}
