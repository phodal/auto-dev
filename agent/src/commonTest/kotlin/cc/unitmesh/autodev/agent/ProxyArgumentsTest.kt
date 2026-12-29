package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.streamjson.ToolCallArgumentsStream
import kotlinx.serialization.json.*
import kotlin.test.*

class ProxyArgumentsTest {
    @Test
    fun splitEscapesAndNestedValuesKeepEarlierPreviewsStable() {
        val args = ToolCallArgumentsStream()
        val first = args.append("{\"items\":[{\"text\":\"hi\\")
        assertEquals(first, args.append("u00"))
        val second = args.append("21\\n\\d\"},t")
        assertSame(second, args.append(""))
        val last = args.append("rue,null],\"n\":-2.5e+")
        assertEquals(Json.parseToJsonElement("""{"items":[{"text":"hi"}]}"""), first)
        assertEquals(Json.parseToJsonElement("""{"items":[{"text":"hi!\n\\d"},true]}"""), second)
        val items = Json.parseToJsonElement("""[{"text":"hi!\n\\d"},true,null]""")
        assertEquals(items, last["items"])
        assertEquals(-2.5, last.getValue("n").jsonPrimitive.double)
        val complete = args.append("2}")
        assertEquals(items, complete["items"])
        assertEquals(-250.0, complete.getValue("n").jsonPrimitive.double)
        assertEquals(complete, args.finish().arguments)
    }

    @Test
    fun omitsMissingValuesAndIgnoresTextAfterTheRoot() {
        val args = ToolCallArgumentsStream()
        assertTrue(args.append("{\"unfinished").isEmpty())
        assertTrue(args.append("\":").isEmpty())
        assertEquals(Json.parseToJsonElement("""{"ok":false}"""), args.append("oops,\"ok\" false} trailing"))
        assertNotNull(args.finish().argumentsError)
        assertTrue(ToolCallArgumentsStream().append("[{\"x\":1}]").isEmpty())
    }

    @Test
    fun largeOpenContainersShareClosedChildrenAndCatchUpOnClose() {
        val args = ToolCallArgumentsStream()
        val before = args.append("{\"fixed\":{\"x\":1},\"values\":[")
        var shown = 0
        repeat(2000) { i ->
            val current = args.append("$i,")
            assertSame(before["fixed"], current["fixed"])
            val size = current.getValue("values").jsonArray.size
            assertTrue(size in shown..(i + 1))
            shown = size
        }
        val result = args.append("2000]}")
        assertEquals((0..2000).toList(), result.getValue("values").jsonArray.map { it.jsonPrimitive.int })
        assertTrue(before.getValue("values").jsonArray.isEmpty())
    }
}
