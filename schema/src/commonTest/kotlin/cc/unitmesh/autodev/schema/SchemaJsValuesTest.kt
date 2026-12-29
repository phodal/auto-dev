@file:OptIn(ExperimentalSerializationApi::class)

package cc.unitmesh.autodev.schema

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SchemaJsValuesTest {
    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun compiled(schema: String) = CompiledSchema(json(schema))

    private fun bigint(text: String) = JsonUnquotedLiteral(text + "n")

    private fun bytes(vararg octets: Int): JsonObject = buildJsonObject {
        put(SCHEMA_BYTES_TAG, SCHEMA_BYTES_MARKER)
        put(SCHEMA_BYTES_DATA, buildJsonArray { octets.forEach { add(JsonPrimitive(it)) } })
    }

    @Test
    fun rejectsNonFiniteNumbersAndKeepsIntegerKind() {
        val number = compiled("""{"type":"number"}""")
        assertFalse(number.check(JsonUnquotedLiteral("NaN")))
        assertFalse(number.check(JsonUnquotedLiteral("Infinity")))
        assertEquals(
            listOf(SchemaViolation("", "type", "expected number, got NaN")),
            number.errors(JsonUnquotedLiteral("NaN")),
        )
        assertTrue(compiled("""{"type":"integer"}""").check(json("1")))
        assertFalse(compiled("""{"type":"integer"}""").check(JsonUnquotedLiteral("NaN")))
    }

    @Test
    fun checksBigintBoundsAndExactMultipleOf() {
        val bounded = compiled("""{"type":"bigint","minimum":0}""")
        assertTrue(bounded.check(bigint("3")))
        assertFalse(bounded.check(bigint("-1")))
        assertFalse(bounded.check(json("3")))
        assertEquals(
            listOf(SchemaViolation("", "type", "expected bigint, got integer")),
            compiled("""{"type":"bigint"}""").errors(json("2")),
        )
        assertEquals(
            listOf(SchemaViolation("", "minimum", "expected >= 0")),
            bounded.errors(bigint("-2")),
        )
        val five = compiled("""{"type":"bigint","multipleOf":5}""")
        val huge = "1" + "0".repeat(400)
        assertTrue(five.check(bigint(huge)))
        assertFalse(five.check(bigint(huge.dropLast(1) + "1")))
        assertFalse(compiled("""{"multipleOf":0}""").check(bigint("4")))
        assertFalse(compiled("""{"multipleOf":0.5}""").check(bigint("3")))
        assertTrue(compiled("""{"type":"bigint","maximum":10,"multipleOf":5}""").check(bigint("10")))
        assertFalse(compiled("""{"type":"bigint","exclusiveMaximum":3}""").check(bigint("3")))
        assertTrue(compiled("""{"type":"bigint","multipleOf":1e2}""").check(bigint("100")))
        assertFalse(compiled("""{"type":"bigint","multipleOf":1e2}""").check(bigint("10")))
        assertTrue(compiled("""{"type":"bigint","multipleOf":1e16}""").check(bigint("10000000000000000")))
        assertFalse(compiled("""{"type":"bigint","multipleOf":1e16}""").check(bigint("10000000000000001")))
        assertTrue(compiled("""{"type":"bigint","multipleOf":1e20}""").check(bigint("100000000000000000000")))
        assertFalse(compiled("""{"type":"bigint","minimum":1e20}""").check(bigint("99999999999999999999")))
        assertFalse(compiled("""{"type":"bigint","maximum":1e20}""").check(bigint("100000000000000000001")))
        val ieee308 =
            "100000000000000001097906362944045541740492309677311846336810682903157585404911491537163328978494688899061249669721172515611590283743140088328307009198146046031271664502933027185697489699588559043338384466165001178426897626212945177628091195786707458122783970171784415105291802893207873272974885715430223118336"
        assertTrue(compiled("""{"type":"bigint","multipleOf":1e308}""").check(bigint(ieee308)))
        assertFalse(compiled("""{"type":"bigint","multipleOf":1e308}""").check(bigint("1" + "0".repeat(308))))
        assertTrue(compiled("""{"type":"bigint","minimum":1e308}""").check(bigint(ieee308)))
        assertFalse(compiled("""{"type":"bigint","minimum":1e308}""").check(bigint("1" + "0".repeat(308))))
        assertTrue(compiled("""{"multipleOf":0.1}""").check(json("0.3")))
        assertFalse(compiled("""{"multipleOf":0.1}""").check(bigint("3")))
    }

    @Test
    fun treatsUndefinedRequiredAndOptionalPropertiesLikeTypeBox() {
        val undefined = JsonUnquotedLiteral("undefined")
        assertTrue(compiled("""{"type":"undefined"}""").check(undefined))
        assertFalse(compiled("""{"type":"undefined"}""").check(JsonNull))
        val requiredUndefined = compiled(
            """{"type":"object","properties":{"selection":{"const":"average"},"principalId":{"type":"undefined"}},
               "required":["selection","principalId"]}"""
        )
        assertTrue(requiredUndefined.check(jsonObject("selection" to JsonPrimitive("average"), "principalId" to undefined)))
        assertEquals(
            listOf(SchemaViolation("/principalId", "required", "missing")),
            requiredUndefined.errors(json("""{"selection":"average"}""")),
        )
        val name = compiled("""{"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}""")
        assertFalse(name.check(jsonObject("name" to undefined)))
        assertEquals(
            listOf(SchemaViolation("/name", "required", "missing")),
            name.errors(jsonObject("name" to undefined)),
        )
        val optional = compiled(
            """{"type":"object","properties":{"path":{"type":"string"},"offset":{"type":"integer"}},
               "required":["path"],"additionalProperties":false}"""
        )
        assertTrue(optional.check(jsonObject("path" to JsonPrimitive("a.ts"), "offset" to undefined)))
        val unknown = compiled("""{"type":"object","properties":{"a":{}},"required":["a"]}""")
        assertTrue(unknown.check(jsonObject("a" to undefined)))
        val union = compiled(
            """{"type":"object","properties":{"a":{"anyOf":[{"type":"string"},{"type":"undefined"}]}},"required":["a"]}"""
        )
        assertTrue(union.check(jsonObject("a" to undefined)))
    }

    @Test
    fun checksBytesSeparatelyFromObjectsAndCountsCodePoints() {
        val payload = compiled("""{"type":"bytes","maxLength":4}""")
        assertTrue(payload.check(bytes(1, 2, 3, 4)))
        assertFalse(payload.check(bytes(1, 2, 3, 4, 5)))
        assertEquals(
            listOf(SchemaViolation("", "maxLength", "expected at most 4 bytes")),
            payload.errors(bytes(1, 2, 3, 4, 5)),
        )
        assertFalse(compiled("""{"type":"object"}""").check(bytes(1)))
        assertFalse(compiled("""{"type":"bytes"}""").check(json("[1,2]")))
        val forged = buildJsonObject {
            put(SCHEMA_BYTES_TAG, JsonPrimitive("bytes"))
            put(SCHEMA_BYTES_DATA, buildJsonArray { add(JsonPrimitive(1)) })
        }
        assertTrue(compiled("""{"type":"object"}""").check(forged))
        assertFalse(compiled("""{"type":"bytes"}""").check(forged))
        val nulKey = "\u0000x"
        val named = CompiledSchema(
            jsonObject(
                "type" to JsonPrimitive("object"),
                "properties" to jsonObject(nulKey to jsonObject("type" to JsonPrimitive("string"))),
                "required" to buildJsonArray { add(JsonPrimitive(nulKey)) },
                "additionalProperties" to JsonPrimitive(false),
            )
        )
        assertTrue(named.check(jsonObject(nulKey to JsonPrimitive("ok"))))
        assertEquals(
            listOf(SchemaViolation("/\u0000x", "required", "missing")),
            named.errors(jsonObject()),
        )
        assertEquals(2, codePointLength("\uD800A"))
        assertEquals(1, codePointLength("\uD800"))
        assertEquals(1, codePointLength("\uD83D\uDE00"))
        assertEquals(2, codePointLength("\uDC00\uD800"))
        assertTrue(compiled("""{"type":"string","minLength":2}""").check(JsonPrimitive("\uDC00\uD800")))
        assertTrue(compiled("""{"type":"string","maxLength":1}""").check(JsonPrimitive("\uD800")))
        assertFalse(compiled("""{"type":"string","maxLength":1}""").check(JsonPrimitive("\uD800A")))
    }

    private fun jsonObject(vararg pairs: Pair<String, JsonElement>): JsonObject =
        JsonObject(linkedMapOf(*pairs))
}
