@file:OptIn(ExperimentalSerializationApi::class)

package cc.unitmesh.autodev.schema

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BytesLengthBoundsTest {
    private fun json(text: String) = Json.parseToJsonElement(text)

    private fun compiled(schema: String) = CompiledSchema(json(schema))

    private fun bytes(count: Int): JsonObject = buildJsonObject {
        put(SCHEMA_BYTES_TAG, SCHEMA_BYTES_MARKER)
        put(SCHEMA_BYTES_DATA, buildJsonArray { repeat(count) { add(JsonPrimitive(it)) } })
    }

    @Test
    fun soleBytesTypeAppliesMinAndMaxLength() {
        val exact = compiled("""{"type":"bytes","maxLength":4,"minLength":2}""")
        assertTrue(exact.check(bytes(2)))
        assertTrue(exact.check(bytes(4)))
        assertFalse(exact.check(bytes(1)))
        assertFalse(exact.check(bytes(5)))
        assertEquals(
            listOf(SchemaViolation("", "maxLength", "expected at most 4 bytes")),
            exact.errors(bytes(5)),
        )
        assertEquals(
            listOf(SchemaViolation("", "minLength", "expected at least 2 bytes")),
            exact.errors(bytes(1)),
        )

        val listed = compiled("""{"type":["bytes"],"maxLength":4,"minLength":2}""")
        assertTrue(listed.check(bytes(4)))
        assertFalse(listed.check(bytes(5)))
        assertFalse(listed.check(bytes(1)))
    }

    @Test
    fun bytesNullUnionKeepsPiLengthRuleAndStringsStayBounded() {
        // Pi applies minLength/maxLength to bytes only when type is solely "bytes".
        val union = compiled("""{"type":["bytes","null"],"maxLength":4,"minLength":2}""")
        assertTrue(union.check(JsonNull))
        assertTrue(union.check(bytes(4)))
        assertTrue(union.check(bytes(5)))
        assertTrue(union.check(bytes(1)))

        val text = compiled("""{"type":["string","null"],"maxLength":4,"minLength":2}""")
        assertTrue(text.check(JsonNull))
        assertTrue(text.check(json("\"abcd\"")))
        assertFalse(text.check(json("\"abcde\"")))
        assertFalse(text.check(json("\"a\"")))
        assertFalse(compiled("""{"type":"bytes","maxLength":4}""").check(json("[1,2,3,4,5]")))
        assertFalse(compiled("""{"type":["string","null"],"maxLength":4}""").check(json("""["a","b"]""")))
    }
}
