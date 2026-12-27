package cc.unitmesh.autodev.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ProxyArgumentsTest {
    @Test
    fun splitEscapesAndNestedValuesKeepEarlierPreviewsStable() {
        val args = ProxyArguments()
        val first = args.append("{\"items\":[{\"text\":\"hi\\")
        assertEquals(first, args.append("u00"))
        val second = args.append("21\\n\\d\"},t")
        assertSame(second, args.append(""))
        val last = args.append("rue,null],\"n\":-2.5e+")
        assertEquals(mapOf("items" to listOf(mapOf("text" to "hi"))), first)
        val item = mapOf("text" to "hi!\n\\d")
        assertEquals(mapOf("items" to listOf(item, true)), second)
        val items = listOf(item, true, null)
        assertEquals(mapOf("items" to items, "n" to -2.5), last)
        assertEquals(mapOf("items" to items, "n" to -250.0), args.append("2}"))
    }

    @Test
    fun omitsMissingValuesAndIgnoresTextAfterTheRoot() {
        val args = ProxyArguments()
        assertEquals(emptyMap<String, Any?>(), args.append("{\"unfinished"))
        assertEquals(emptyMap<String, Any?>(), args.append("\":"))
        assertEquals(mapOf("ok" to false), args.append("oops,\"ok\" false} trailing"))
        assertEquals(emptyMap<String, Any?>(), ProxyArguments().append("[{\"x\":1}]"))
    }

    @Test
    fun largeOpenContainersShareClosedChildrenAndCatchUpOnClose() {
        val args = ProxyArguments()
        val before = args.append("{\"fixed\":{\"x\":1},\"values\":[") as Map<*, *>
        var shown = 0
        repeat(2000) { i ->
            val current = args.append("$i,") as Map<*, *>
            assertSame(before["fixed"], current["fixed"])
            val size = (current["values"] as List<*>).size
            assertTrue(size in shown..(i + 1))
            shown = size
        }
        val result = args.append("2000]}") as Map<*, *>
        assertEquals((0..2000).map { it.toDouble() }, result["values"])
        assertEquals(emptyList<Any?>(), before["values"])
    }
}
