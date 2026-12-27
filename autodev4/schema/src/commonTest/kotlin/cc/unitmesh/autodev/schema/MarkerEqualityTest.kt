@file:OptIn(ExperimentalSerializationApi::class)

package cc.unitmesh.autodev.schema

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MarkerEqualityTest {
    private fun compiled(schema: JsonElement) = CompiledSchema(schema)

    private fun bytes(vararg octets: Int): JsonObject = buildJsonObject {
        put(SCHEMA_BYTES_TAG, SCHEMA_BYTES_MARKER)
        put(SCHEMA_BYTES_DATA, buildJsonArray { octets.forEach { add(JsonPrimitive(it)) } })
    }

    private fun forged(vararg octets: Int): JsonObject = buildJsonObject {
        put(SCHEMA_BYTES_TAG, JsonPrimitive("bytes"))
        put(SCHEMA_BYTES_DATA, buildJsonArray { octets.forEach { add(JsonPrimitive(it)) } })
    }

    private fun array(vararg items: JsonElement): JsonArray = buildJsonArray { items.forEach { add(it) } }

    private fun jsonObject(vararg pairs: Pair<String, JsonElement>): JsonObject =
        JsonObject(linkedMapOf(*pairs))

    @Test
    fun uniqueItemsKeepsBytesDistinctFromOrdinaryNulKeyObjects() {
        val unique = compiled(jsonObject("type" to JsonPrimitive("array"), "uniqueItems" to JsonPrimitive(true)))
        assertTrue(unique.check(array(bytes(1), forged(1))))
        assertTrue(unique.check(array(forged(1), bytes(1))))
        assertFalse(unique.check(array(bytes(1), bytes(1))))
        assertFalse(unique.check(array(forged(1), forged(1))))
        assertTrue(unique.check(array(bytes(1), bytes(2))))
        assertTrue(unique.check(array(bytes(1), forged(2))))
    }

    @Test
    fun constAndEnumKeepBytesDistinctFromOrdinaryNulKeyObjects() {
        val forgedConst = compiled(jsonObject("const" to forged(1)))
        assertTrue(forgedConst.check(forged(1)))
        assertFalse(forgedConst.check(bytes(1)))
        val bytesConst = compiled(jsonObject("const" to bytes(1)))
        assertTrue(bytesConst.check(bytes(1)))
        assertFalse(bytesConst.check(forged(1)))
        assertFalse(bytesConst.check(bytes(2)))

        val forgedEnum = compiled(jsonObject("enum" to array(forged(1), JsonPrimitive("ok"))))
        assertTrue(forgedEnum.check(forged(1)))
        assertFalse(forgedEnum.check(bytes(1)))
        val bytesEnum = compiled(jsonObject("enum" to array(bytes(1), forged(2))))
        assertTrue(bytesEnum.check(bytes(1)))
        assertTrue(bytesEnum.check(forged(2)))
        assertFalse(bytesEnum.check(forged(1)))
        assertFalse(bytesEnum.check(bytes(2)))
    }

    @Test
    fun nestedUniqueItemsConstAndEnumStayMarkerAware() {
        val unique = compiled(jsonObject("type" to JsonPrimitive("array"), "uniqueItems" to JsonPrimitive(true)))
        assertTrue(unique.check(array(jsonObject("data" to bytes(1)), jsonObject("data" to forged(1)))))
        assertFalse(unique.check(array(jsonObject("data" to bytes(1)), jsonObject("data" to bytes(1)))))
        assertTrue(unique.check(array(array(bytes(1)), array(forged(1)))))
        assertFalse(unique.check(array(array(bytes(1)), array(bytes(1)))))

        val nestedConst = compiled(jsonObject("const" to jsonObject("data" to forged(1))))
        assertTrue(nestedConst.check(jsonObject("data" to forged(1))))
        assertFalse(nestedConst.check(jsonObject("data" to bytes(1))))
        val nestedBytesConst = compiled(jsonObject("const" to array(bytes(1))))
        assertTrue(nestedBytesConst.check(array(bytes(1))))
        assertFalse(nestedBytesConst.check(array(forged(1))))

        val nestedEnum = compiled(jsonObject("enum" to array(jsonObject("data" to bytes(1)))))
        assertTrue(nestedEnum.check(jsonObject("data" to bytes(1))))
        assertFalse(nestedEnum.check(jsonObject("data" to forged(1))))
    }

    @Test
    fun ordinaryNulKeysStayComparableAndUsable() {
        val nul = "\u0000x"
        val unique = compiled(jsonObject("type" to JsonPrimitive("array"), "uniqueItems" to JsonPrimitive(true)))
        assertFalse(unique.check(array(jsonObject(nul to JsonPrimitive(1)), jsonObject(nul to JsonPrimitive(1)))))
        assertTrue(unique.check(array(jsonObject(nul to JsonPrimitive(1)), jsonObject(nul to JsonPrimitive(2)))))

        val named = compiled(
            jsonObject(
                "type" to JsonPrimitive("object"),
                "properties" to jsonObject(nul to jsonObject("type" to JsonPrimitive("string"))),
                "required" to array(JsonPrimitive(nul)),
                "additionalProperties" to JsonPrimitive(false),
            )
        )
        assertTrue(named.check(jsonObject(nul to JsonPrimitive("ok"))))
        assertFalse(named.check(jsonObject()))

        val tagged = compiled(jsonObject("const" to jsonObject(SCHEMA_BYTES_TAG to JsonPrimitive("bytes"))))
        assertTrue(tagged.check(jsonObject(SCHEMA_BYTES_TAG to JsonPrimitive("bytes"))))
        assertFalse(tagged.check(bytes(1)))
    }
}
