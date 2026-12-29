@file:OptIn(ExperimentalSerializationApi::class)

package cc.unitmesh.autodev.schema

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SchemaConversionTest {
    private fun convertSchemaValue(schema: JsonElement, value: JsonElement) =
        CompiledSchema(schema, unresolvedRefs = "reject").convertOnly(value)

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun convert(schema: String, value: JsonElement): JsonElement =
        convertSchemaValue(json(schema), value)

    private fun convert(schema: String, value: String): JsonElement = convert(schema, json(value))

    private fun check(schema: String, value: JsonElement): Boolean = CompiledSchema(json(schema)).check(value)

    private fun bigint(digits: String): JsonElement = JsonUnquotedLiteral(digits + "n")

    private val undefined: JsonElement = JsonUnquotedLiteral("undefined")

    @Test
    fun leavesAnyUnknownAndNeverUnchanged() {
        for (schema in listOf("{}", """{"not":{}}""")) {
            assertEquals(JsonNull, convert(schema, JsonNull))
            assertEquals(undefined, convert(schema, undefined))
            assertEquals(JsonPrimitive("hello"), convert(schema, JsonPrimitive("hello")))
            assertEquals(json("42"), convert(schema, "42"))
            assertEquals(JsonPrimitive(true), convert(schema, "true"))
            assertEquals(json("""{"x":1}"""), convert(schema, """{"x":1}"""))
            assertEquals(json("[1,2,3]"), convert(schema, "[1,2,3]"))
        }
    }

    @Test
    fun convertsArrayItemsAndWrapsASingleValue() {
        val numbers = """{"type":"array","items":{"type":"number"}}"""
        assertEquals(
            json("""[1,3.14,1,3.14,1,0,1,0,"hello"]"""),
            convert(numbers, """[1,3.14,"1","3.14",true,false,"true","false","hello"]"""),
        )
        assertEquals(
            json("""[true,3.14,true,"3.14",true,false,true,false,"hello"]"""),
            convert(
                """{"type":"array","items":{"type":"boolean"}}""",
                """[1,3.14,"1","3.14",true,false,"true","false","hello"]""",
            ),
        )
        assertEquals(
            json("""["1","3.14","1","3.14","true","false","true","false","hello"]"""),
            convert(
                """{"type":"array","items":{"type":"string"}}""",
                """[1,3.14,"1","3.14",true,false,"true","false","hello"]""",
            ),
        )
        assertEquals(json("[1]"), convert(numbers, JsonPrimitive("1")))
        assertEquals(json("[]"), convert(numbers, "[]"))
        assertEquals(json("[42]"), convert(numbers, "42"))
        assertEquals(json("[true]"), convert("""{"type":"array","items":{"type":"boolean"}}""", "true"))
        assertEquals(json("[null]"), convert("""{"type":"array","items":{"type":"null"}}""", JsonNull))
        assertEquals(JsonArray(listOf(undefined)), convert("""{"type":"array","items":{}}""", undefined))
        assertEquals(JsonArray(listOf(bigint("1"))), convert("""{"type":"array","items":{"type":"bigint"}}""", bigint("1")))
        assertEquals(json("[{}]"), convert("""{"type":"array","items":{"type":"object"}}""", "{}"))
        assertEquals(json("""[{"x":1}]"""), convert("""{"type":"array","items":{"type":"object","properties":{"x":{"type":"number"}}}}""", """{"x":1}"""))
        assertEquals(json("[42]"), convert(numbers, JsonPrimitive("42")))
        assertEquals(json("[true]"), convert("""{"type":"array","items":{"type":"boolean"}}""", JsonPrimitive("true")))
        assertEquals(json("[false]"), convert("""{"type":"array","items":{"type":"boolean"}}""", "0"))
        assertEquals(json("""["hello"]"""), convert(numbers, JsonPrimitive("hello")))
        assertEquals(json("[1]"), convert(numbers, "[1]"))
        val nested = """{"type":"array","items":{"type":"array","items":{"type":"number"}}}"""
        val nestedConverted = convert(nested, "[1,2,3]")
        assertEquals(json("[[1],[2],[3]]"), nestedConverted)
        assertTrue(check(nested, nestedConverted))
        assertEquals(json("""[{"0":1,"length":1}]"""), convert(numbers, """{"0":1,"length":1}"""))
        val wrapped = convert(nested, "42")
        assertEquals(json("[[42]]"), wrapped)
        assertTrue(check(nested, wrapped))
    }

    @Test
    fun convertsArrayUnionsAndIntersects() {
        val unionItems = """{"type":"array","items":{"anyOf":[{"type":"number"},{"type":"string"}]}}"""
        assertTrue(check(unionItems, convert(unionItems, "1")))
        assertTrue(check(unionItems, convert(unionItems, JsonPrimitive("hello"))))
        assertTrue(check(unionItems, convert(unionItems, """[1,"hello",true,"3.14"]""")))
        val arrayOrString = """{"anyOf":[{"type":"array","items":{"type":"number"}},{"type":"string"}]}"""
        assertTrue(check(arrayOrString, convert(arrayOrString, JsonPrimitive("1"))))
        val nestedUnion = """{"type":"array","items":{"anyOf":[{"type":"array","items":{"type":"number"}},{"type":"string"}]}}"""
        assertTrue(check(nestedUnion, convert(nestedUnion, "42")))
        val intersectItems =
            """{"type":"array","items":{"allOf":[{"type":"object","properties":{"x":{"type":"number"}}},{"type":"object","properties":{"y":{"type":"number"}}}]}}"""
        assertTrue(check(intersectItems, convert(intersectItems, """{"x":1,"y":2}""")))
        assertTrue(check(intersectItems, convert(intersectItems, """[{"x":"1","y":"2"},{"x":"3","y":"4"}]""")))
        val twoArrays = """{"allOf":[{"type":"array","items":{"type":"number"}},{"type":"array","items":{"type":"number"}}]}"""
        assertTrue(check(twoArrays, convert(twoArrays, "42")))
        val arrayAndObject = """{"allOf":[{"type":"array","items":{"type":"number"}},{"type":"object","properties":{"x":{"type":"number"}}}]}"""
        assertFalse(check(arrayAndObject, convert(arrayAndObject, "42")))
    }

    @Test
    fun convertsBooleansFromTypeBoxRules() {
        val schema = """{"type":"boolean"}"""
        assertEquals(JsonPrimitive(true), convert(schema, JsonPrimitive("1")))
        assertEquals(JsonPrimitive("3.14"), convert(schema, JsonPrimitive("3.14")))
        assertEquals(JsonPrimitive(true), convert(schema, JsonPrimitive("true")))
        assertEquals(JsonPrimitive(false), convert(schema, JsonPrimitive("false")))
        assertEquals(JsonPrimitive(true), convert(schema, "1"))
        assertEquals(json("3.14"), convert(schema, "3.14"))
        assertEquals(json("1.1"), convert(schema, "1.1"))
        assertEquals(JsonPrimitive(true), convert(schema, "true"))
        assertEquals(JsonPrimitive(false), convert(schema, "false"))
        assertEquals(JsonPrimitive("hello"), convert(schema, JsonPrimitive("hello")))
        assertEquals(JsonPrimitive(true), convert(schema, JsonPrimitive("TRUE")))
        assertEquals(JsonPrimitive(false), convert(schema, JsonPrimitive("0")))
        assertEquals(JsonPrimitive(false), convert("""{"type":"boolean","default":true}""", JsonPrimitive("0")))
        assertEquals(JsonPrimitive(true), convert("""{"type":"boolean","default":false}""", JsonPrimitive("1")))
        assertEquals(JsonPrimitive("2"), convert("""{"type":"boolean","default":true}""", JsonPrimitive("2")))
        assertEquals(JsonPrimitive(false), convert(schema, "0"))
        assertEquals(JsonPrimitive(true), convert(schema, bigint("1")))
        assertEquals(JsonPrimitive(true), convert(schema, "1"))
        assertEquals(json("2"), convert(schema, "2"))
        assertEquals(json("{}"), convert(schema, "{}"))
        assertEquals(json("[]"), convert(schema, "[]"))
        assertEquals(JsonPrimitive(false), convert(schema, bigint("0")))
        assertEquals(JsonPrimitive(true), convert(schema, bigint("1")))
        assertEquals(bigint("2"), convert(schema, bigint("2")))
        assertEquals(JsonPrimitive(false), convert(schema, JsonNull))
        assertEquals(JsonPrimitive(false), convert(schema, undefined))
    }

    @Test
    fun convertsEnumsObjectsAndRecords() {
        val enumerated = """{"type":"object","properties":{"x":{"enum":[1,2,"hello"]}}}"""
        assertEquals(json("""{"x":1}"""), convert(enumerated, """{"x":"1"}"""))
        assertEquals(json("""{"x":2}"""), convert(enumerated, """{"x":"2"}"""))
        assertEquals(json("""{"x":"hello"}"""), convert(enumerated, """{"x":"hello"}"""))
        assertEquals(json("""{"x":"world"}"""), convert(enumerated, """{"x":"world"}"""))
        assertEquals(
            json("""{"x":42,"y":true,"z":"hello"}"""),
            convert(
                """{"type":"object","properties":{"x":{"type":"number"},"y":{"type":"boolean"},"z":{"type":"boolean"}}}""",
                """{"x":"42","y":"true","z":"hello"}""",
            ),
        )
        assertEquals(
            json("""{"x":42,"y":true,"z":"hello"}"""),
            convert(
                """{"type":"object","properties":{"x":{"type":"number"},"y":{"type":"boolean"}}}""",
                """{"x":"42","y":"true","z":"hello"}""",
            ),
        )
        assertEquals(json("{}"), convert("""{"type":"object","properties":{"x":{"type":"number"}}}""", "{}"))
        assertEquals(
            json("""{"x":1,"y":null}"""),
            convert(
                """{"type":"object","properties":{"x":{"type":"number"}},"additionalProperties":{"type":"null"}}""",
                """{"x":"1","y":0}""",
            ),
        )
        val optional = """{"type":"object","properties":{"x":{"type":"number"}}}"""
        assertEquals(json("""{"x":1}"""), convert(optional, """{"x":1}"""))
        assertEquals(json("""{"x":1}"""), convert(optional, """{"x":"1"}"""))
        assertEquals(
            kotlinx.serialization.json.buildJsonObject { put("x", undefined) },
            convert(optional, kotlinx.serialization.json.buildJsonObject { put("x", undefined) }),
        )
        assertEquals(
            json("""{"x":42,"y":24,"z":"hello"}"""),
            convert("""{"type":"object","additionalProperties":{"type":"number"}}""", """{"x":"42","y":"24","z":"hello"}"""),
        )
        val recordOrNull = """{"anyOf":[{"type":"null"},{"type":"object","additionalProperties":{}}]}"""
        assertEquals(json("{}"), convert(recordOrNull, "{}"))
        assertEquals(json("{}"), convert("""{"anyOf":[{"type":"object","additionalProperties":{}},{"type":"null"}]}""", "{}"))
        assertEquals(JsonNull, convert(recordOrNull, JsonNull))
        assertEquals(JsonNull, convert(recordOrNull, JsonPrimitive("NULL")))
        assertEquals(
            JsonNull,
            convert("""{"anyOf":[{"type":"object","additionalProperties":{}},{"type":"null"}]}""", JsonPrimitive("NULL")),
        )
        assertEquals(
            json("""{"0":1,"x":null}"""),
            convert(
                """{"type":"object","patternProperties":{"^(0|[1-9][0-9]*)$":{"type":"number"}},"additionalProperties":{"type":"null"}}""",
                """{"0":"1","x":0}""",
            ),
        )
    }

    @Test
    fun convertsIntegersNumbersNullsAndStrings() {
        val integer = """{"type":"integer"}"""
        assertEquals(json("3"), convert(integer, JsonPrimitive("3.14")))
        assertEquals(json("42"), convert(integer, JsonPrimitive("42")))
        assertEquals(json("1"), convert(integer, "true"))
        assertEquals(json("0"), convert(integer, "false"))
        assertEquals(json("3"), convert(integer, "3.14"))
        assertEquals(JsonPrimitive("hello"), convert(integer, JsonPrimitive("hello")))
        assertEquals(json("-100"), convert(integer, JsonPrimitive("-100")))
        assertEquals(json("42"), convert(integer, "42"))
        assertEquals(json("{}"), convert(integer, "{}"))
        assertEquals(json("[]"), convert(integer, "[]"))
        assertEquals(json("1738213389080"), convert(integer, "1738213389080"))
        assertEquals(json("1738213389080"), convert(integer, "1738213389080.5555"))
        assertEquals(json("1738213389080"), convert(integer, JsonPrimitive("1738213389080")))
        assertEquals(json("1738213389080"), convert(integer, JsonPrimitive("1738213389080.555")))
        val negativeZero = convert(integer, JsonPrimitive("-0"))
        assertEquals(-0.0, (negativeZero as JsonPrimitive).content.toDouble())
        assertTrue(1.0 / negativeZero.content.toDouble() < 0.0)

        val number = """{"type":"number"}"""
        assertEquals(json("3.14"), convert(number, JsonPrimitive("3.14")))
        assertEquals(json("42"), convert(number, JsonPrimitive("42")))
        assertEquals(json("1"), convert(number, "true"))
        assertEquals(json("0"), convert(number, "false"))
        assertEquals(json("3.14"), convert(number, "3.14"))
        assertEquals(JsonPrimitive("hello"), convert(number, JsonPrimitive("hello")))
        assertEquals(json("0"), convert(number, bigint("0")))
        assertEquals(bigint("10000000000000000000000000000000000000000000000000000"), convert(number, bigint("10000000000000000000000000000000000000000000000000000")))
        assertEquals(json("0"), convert(number, JsonNull))
        assertEquals(json("0"), convert(number, JsonPrimitive("false")))
        assertEquals(json("1"), convert(number, JsonPrimitive("true")))
        assertEquals(json("123"), convert(number, JsonPrimitive("123")))
        assertEquals(json("123.456"), convert(number, JsonPrimitive("123.456")))
        assertEquals(json("123"), convert(number, JsonPrimitive("123n")))
        assertEquals(json("0"), convert(number, undefined))
        assertEquals(JsonPrimitive("90071992547409910n"), convert(number, JsonPrimitive("90071992547409910n")))

        val nul = """{"type":"null"}"""
        assertEquals(JsonNull, convert(nul, JsonPrimitive("null")))
        assertEquals(JsonNull, convert(nul, JsonPrimitive("NULL")))
        assertEquals(JsonPrimitive("nil"), convert(nul, JsonPrimitive("nil")))
        assertEquals(JsonNull, convert(nul, JsonPrimitive("undefined")))
        assertEquals(JsonPrimitive("hello"), convert(nul, JsonPrimitive("hello")))
        assertEquals(JsonNull, convert(nul, JsonNull))
        assertEquals(JsonNull, convert(nul, "0"))
        assertEquals(JsonNull, convert(nul, "false"))
        assertEquals(JsonNull, convert(nul, JsonPrimitive("")))
        assertEquals(JsonNull, convert(nul, bigint("0")))
        assertEquals(bigint("1"), convert(nul, bigint("1")))
        assertEquals(JsonPrimitive(true), convert(nul, "true"))
        assertEquals(json("1"), convert(nul, "1"))
        assertEquals(JsonNull, convert(nul, undefined))

        val string = """{"type":"string"}"""
        assertEquals(JsonPrimitive("3.14"), convert(string, "3.14"))
        assertEquals(JsonPrimitive("3"), convert(string, "3"))
        assertEquals(JsonPrimitive("true"), convert(string, "true"))
        assertEquals(JsonPrimitive("false"), convert(string, "false"))
        assertEquals(JsonPrimitive("12345"), convert(string, bigint("12345")))
        assertEquals(JsonPrimitive("hello"), convert(string, JsonPrimitive("hello")))
        assertEquals(JsonPrimitive("42"), convert(string, "42"))
        assertEquals(JsonPrimitive("42"), convert(string, bigint("42")))
        assertEquals(json("{}"), convert(string, "{}"))
        assertEquals(json("[]"), convert(string, "[]"))
        assertEquals(JsonPrimitive("null"), convert(string, JsonNull))
        assertEquals(JsonPrimitive(""), convert(string, undefined))
    }

    @Test
    fun convertsLiteralsTuplesUnionsAndIntersects() {
        assertEquals(JsonPrimitive("1"), convert("""{"const":"1"}""", "1"))
        assertEquals(json("2"), convert("""{"const":"1"}""", "2"))
        assertEquals(JsonPrimitive("true"), convert("""{"const":"true"}""", "true"))
        assertEquals(json("3.14"), convert("""{"const":3.14}""", JsonPrimitive("3.14")))
        assertEquals(JsonPrimitive("3.15"), convert("""{"const":3.14}""", JsonPrimitive("3.15")))
        assertEquals(json("1"), convert("""{"const":1}""", "true"))
        assertEquals(json("0"), convert("""{"const":0}""", "false"))
        assertEquals(JsonPrimitive(true), convert("""{"const":2}""", "true"))
        assertEquals(json("3.14"), convert("""{"const":true}""", "3.14"))
        assertEquals(JsonPrimitive(true), convert("""{"const":true}""", "1"))
        assertEquals(JsonPrimitive(true), convert("""{"const":true}""", JsonPrimitive("true")))
        assertEquals(JsonPrimitive(false), convert("""{"const":false}""", JsonPrimitive("false")))
        assertEquals(JsonPrimitive(true), convert("""{"const":true}""", JsonPrimitive("1")))
        assertEquals(JsonPrimitive(false), convert("""{"const":false}""", JsonPrimitive("0")))
        assertEquals(JsonPrimitive("2"), convert("""{"const":false}""", JsonPrimitive("2")))
        assertEquals(bigint("100"), convertSchemaValue(bigintConst("100"), bigint("100")))
        assertEquals(bigint("100"), convertSchemaValue(bigintConst("100"), json("100")))
        assertEquals(bigint("1"), convertSchemaValue(bigintConst("1"), JsonPrimitive("true")))
        assertEquals(bigint("0"), convertSchemaValue(bigintConst("0"), JsonPrimitive("false")))
        assertEquals(bigint("1"), convertSchemaValue(bigintConst("1"), JsonPrimitive("1")))
        assertEquals(bigint("0"), convertSchemaValue(bigintConst("0"), JsonPrimitive("0")))
        assertEquals(JsonPrimitive("2"), convertSchemaValue(bigintConst("100"), JsonPrimitive("2")))

        val tuple = """{"type":"array","prefixItems":[{"type":"number"},{"type":"number"}],"items":false}"""
        assertEquals(json("[1,1]"), convert(tuple, """["1","true"]"""))
        assertEquals(json("[1]"), convert(tuple, """["1"]"""))
        assertEquals(json("""[1,2,"3"]"""), convert(tuple, """["1","2","3"]"""))
        assertEquals(JsonPrimitive("not an array"), convert(tuple, JsonPrimitive("not an array")))
        assertEquals(json("42"), convert(tuple, "42"))
        assertEquals(JsonNull, convert(tuple, JsonNull))
        assertEquals(json("""{"0":"1","1":"2"}"""), convert(tuple, """{"0":"1","1":"2"}"""))

        val unionObject = """{"type":"object","properties":{"x":{"anyOf":[{"type":"number"},{"type":"null"}]}}}"""
        assertEquals(json("""{"x":42}"""), convert(unionObject, """{"x":"42"}"""))
        assertEquals(json("""{"x":null}"""), convert(unionObject, """{"x":"null"}"""))
        assertEquals(json("""{"x":"hello"}"""), convert(unionObject, """{"x":"hello"}"""))
        assertEquals(
            json("""{"x":true}"""),
            convert("""{"type":"object","properties":{"x":{"anyOf":[{"type":"boolean"},{"type":"number"}]}}}""", """{"x":"1"}"""),
        )
        val intersectUnion =
            """{"allOf":[{"anyOf":[{"type":"object","properties":{"a":{"type":"number"}}},{"type":"object","properties":{"b":{"type":"number"}}}]},{"type":"object","properties":{"c":{"type":"number"}}}]}"""
        // A branch without a required member already accepts the value. Only c changes.
        assertEquals(json("""{"a":"1","c":2}"""), convert(intersectUnion, """{"a":"1","c":"2"}"""))
        assertEquals(json("""{"b":"1","c":2}"""), convert(intersectUnion, """{"b":"1","c":"2"}"""))
        assertEquals(json("""{"a":1,"b":"2","c":3}"""), convert(intersectUnion, """{"a":"1","b":"2","c":"3"}"""))
        val objectUnion =
            """{"anyOf":[{"type":"object","properties":{"type":{"const":"A"},"values":{"anyOf":[{"type":"string"},{"type":"number"}]}}},{"type":"object","properties":{"type":{"const":"B"},"values":{"type":"string"}}}]}"""
        assertEquals(json("""[{"type":"A","values":1}]"""), convert(objectUnion, """[{"type":"A","values":1}]"""))
        val recordUnion =
            """{"anyOf":[{"type":"object","patternProperties":{"^values$":{"anyOf":[{"type":"string"},{"type":"number"}]}}},{"type":"object","patternProperties":{"^type$":{"anyOf":[{"type":"string"},{"type":"number"}]}}}]}"""
        assertEquals(json("""[{"type":"A","values":1}]"""), convert(recordUnion, """[{"type":"A","values":1}]"""))

        assertEquals(
            json("""{"x":1,"y":2}"""),
            convert(
                """{"allOf":[{"type":"object","properties":{"x":{"type":"number"}}},{"type":"object","properties":{"y":{"type":"number"}}}]}""",
                """{"x":"1","y":"2"}""",
            ),
        )
        assertEquals(
            json("""{"x":1,"y":2}"""),
            convert(
                """{"allOf":[{"type":"number"},{"type":"object","properties":{"x":{"type":"number"}}},{"type":"object","properties":{"y":{"type":"number"}}}]}""",
                """{"x":"1","y":"2"}""",
            ),
        )
        assertEquals(
            json("""{"x":3,"y":4}"""),
            convert(
                """{"allOf":[{"type":"object","properties":{"x":{"type":"number"}}},{"type":"object","properties":{"y":{"type":"number"}}},{"type":"number"}]}""",
                """{"x":"3","y":"4"}""",
            ),
        )
        assertEquals(
            json("123"),
            convert(
                """{"allOf":[{"type":"number"},{"type":"object","properties":{"x":{"type":"number"}}},{"type":"object","properties":{"y":{"type":"number"}}}]}""",
                JsonPrimitive("123"),
            ),
        )
        assertEquals(JsonPrimitive("1"), convert("""{"type":"string","pattern":"^(1|2|3)$"}""", "1"))
        assertEquals(JsonPrimitive("4"), convert("""{"type":"string","pattern":"^(1|2|3)$"}""", "4"))
        assertEquals(
            json("""{"test":"123b"}"""),
            convert("""{"type":"object","properties":{"test":{"type":"string"}}}""", """{"test":"123b"}"""),
        )
    }

    @Test
    fun convertsRefsRecursiveUnionsAndKeepsUnchangedIdentity() {
        val refs = """
            {"type":"object","properties":{"item":{"${'$'}ref":"#/${'$'}defs/item"}},
             "${'$'}defs":{"item":{"type":"object","properties":{"id":{"type":"integer"}}}}}
        """.trimIndent()
        assertEquals(json("""{"item":{"id":7}}"""), convert(refs, """{"item":{"id":"7"}}"""))
        val tree =
            """{"anyOf":[{"type":"number"},{"type":"array","items":{"${'$'}ref":"#"}}]}"""
        assertEquals(json("42"), convert(tree, JsonPrimitive("42")))
        assertEquals(json("[1,2,[2]]"), convert(tree, """[1,"2",["2"]]"""))
        assertEquals(json("{}"), convert(tree, "{}"))
        val unchanged = json("""{"a":1}""")
        assertSame(unchanged, convert("""{"type":"object","properties":{"a":{"type":"number"}}}""", unchanged))
        val pattern =
            """{"type":"object","properties":{"a":{"type":"number"}},"patternProperties":{"^n_":{"type":"number"}},"additionalProperties":{"type":"boolean"}}"""
        assertEquals(json("""{"a":1,"n_x":2,"other":true}"""), convert(pattern, """{"a":"1","n_x":"2","other":"true"}"""))
        val siblingUnion =
            """{"type":"object","properties":{"a":{"type":"integer"},"b":{"type":"integer"}},"anyOf":[{"required":["a"]},{"required":["b"]}]}"""
        assertEquals(json("""{"a":3}"""), convert(siblingUnion, """{"a":"3.5"}"""))
        val membersAfterUnion =
            """{"type":"object","anyOf":[{"type":"object","properties":{"a":{"type":"array","items":{"type":"integer"}}},"required":["a"]},{"type":"object","properties":{"b":{"type":"boolean"}},"required":["b"]}],"properties":{"c":{"type":"integer"}},"required":["c"]}"""
        assertEquals(json("""{"a":[3],"c":2}"""), convert(membersAfterUnion, """{"a":"3","c":"2"}"""))
    }

    @Test
    fun convertsBigIntAndUndefinedTypes() {
        assertEquals(bigint("42"), convert("""{"type":"bigint"}""", JsonPrimitive("42")))
        assertEquals(bigint("12"), convert("""{"type":"bigint"}""", JsonPrimitive("12n")))
        assertEquals(bigint("12"), convert("""{"type":"bigint"}""", JsonPrimitive("12.9")))
        assertEquals(bigint("3"), convert("""{"type":"bigint"}""", "3.7"))
        assertEquals(bigint("1"), convert("""{"type":"bigint"}""", "true"))
        assertEquals(JsonPrimitive("x"), convert("""{"type":"bigint"}""", JsonPrimitive("x")))
        for (value in listOf(JsonNull, json("0"), bigint("0"), JsonPrimitive(false), JsonPrimitive(""), JsonPrimitive("0"), JsonPrimitive("null"), JsonPrimitive("undefined"))) {
            assertEquals(undefined, convert("""{"type":"undefined"}""", value))
        }
        assertEquals(JsonPrimitive("x"), convert("""{"type":"undefined"}""", JsonPrimitive("x")))
    }

    @Test
    fun convertsFiniteNumbersToBigIntWithoutNarrowingThroughLong() {
        val schema = """{"type":"bigint"}"""
        for ((number, digits) in listOf(
            "0.5" to "0",
            "3.75" to "3",
            "9007199254740994" to "9007199254740994",
            "9223372036854775808" to "9223372036854775808",
            "1e20" to "100000000000000000000",
            // The exact binary64 integer differs from the shortest decimal representation.
            "1e23" to "99999999999999991611392",
        )) {
            assertEquals(bigint(digits), convert(schema, json(number)), number)
            val negative = if (digits == "0") digits else "-$digits"
            assertEquals(bigint(negative), convert(schema, json("-$number")), "-$number")
        }
        assertEquals(bigint("0"), convert(schema, JsonUnquotedLiteral("-0")))
        val literal = bigintConst("100000000000000000000")
        assertEquals(bigint("100000000000000000000"), convertSchemaValue(literal, json("1e20")))
    }

    private fun bigintConst(digits: String): JsonElement =
        kotlinx.serialization.json.buildJsonObject { put("const", bigint(digits)) }
}
