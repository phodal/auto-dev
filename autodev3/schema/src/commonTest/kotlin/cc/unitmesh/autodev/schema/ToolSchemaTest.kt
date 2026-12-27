package cc.unitmesh.autodev.schema

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame

class ToolSchemaTest {
    private fun obj(json: String) = Json.parseToJsonElement(json).jsonObject

    private fun validate(schema: String, input: String): JsonObject =
        validateToolArguments("echo", obj(schema), obj(input))

    private fun failure(schema: String, input: String): String =
        assertFailsWith<IllegalArgumentException> { validate(schema, input) }.message.orEmpty()

    private fun required(rule: String) =
        """{"type":"object","properties":{"value":$rule},"required":["value"]}"""

    @Test
    fun coercesRequiredPrimitivesAndSingleItems() {
        fun check(rule: String, input: String, expected: String) {
            val result = validate(required(rule), """{"value":$input}""")
            assertEquals(obj("""{"value":$expected}"""), result, "$rule with $input")
        }
        check("""{"type":"number"}""", "\"42\"", "42")
        check("""{"type":"number"}""", "true", "1")
        check("""{"type":"number"}""", "null", "0")
        check("""{"type":"integer"}""", "\"-42.9\"", "-42")
        check("""{"type":"boolean"}""", "\"1\"", "true")
        check("""{"type":"boolean"}""", "\"FALSE\"", "false")
        check("""{"type":"boolean"}""", "0", "false")
        check("""{"type":"null"}""", "\"\"", "null")
        check("""{"type":"null"}""", "false", "null")
        check("""{"type":"string"}""", "null", "\"null\"")
        check("""{"type":"string"}""", "true", "\"true\"")
        check("""{"type":"array","items":{"type":"number"}}""", "\"7\"", "[7]")
        check("""{"type":["number","string"]}""", "\"1\"", "\"1\"")
        check("""{"type":["boolean","number"]}""", "\"1\"", "1")
        check("""{"type":["array","null"],"items":{"type":"string"}}""", "null", "null")
    }

    @Test
    fun dropsOnlyOptionalNonNullableFieldsAndLeavesTranscriptAlone() {
        val schema = obj("""
            {
              "properties":{
                "items":{"type":"array","items":{"type":"object","properties":{
                  "limit":{"type":"integer","default":5},
                  "active":{"type":"boolean"},
                  "note":{"anyOf":[{"type":"string"},{"type":"null"}]},
                  "ref":{"${'$'}ref":"#/${'$'}defs/value"}
                }}},
                "absent":{"type":"integer","default":9}
              },
              "${'$'}defs":{"value":{"oneOf":[{"type":"number"},{"type":"null"}]}}
            }
        """)
        val input = """{"items":[{"limit":null,"active":"true","note":null,"ref":null}],"extra":"keep"}"""
        val arguments = obj(input)
        val result = validateToolArguments("echo", schema, arguments)
        assertEquals(obj("""{"items":[{"active":true,"note":null,"ref":null}],"extra":"keep"}"""), result)
        assertEquals(obj(input), arguments)
        val unchanged = validateToolArguments("echo", schema, result)
        assertEquals(result, unchanged)
        assertNotSame(result, unchanged)
    }

    @Test
    fun reportsOriginalArgumentsAndRejectsInvalidConversions() {
        assertEquals(
            """
            Validation failed for tool "echo":
              - value: expected number, got string

            Received arguments:
            {
              "value": "many"
            }
            """.trimIndent(),
            failure(required("""{"type":"number"}"""), """{"value":"many"}""")
        )
        for ((type, input) in listOf("integer" to "\"4x\"", "boolean" to "\"yes\"", "null" to "\"nil\"",
            "string" to """{"nested":true}""")) {
            assertContains(failure(required("""{"type":"$type"}"""), """{"value":$input}"""), "value: expected $type")
        }
    }

    @Test
    fun reportsMissingUnknownAndOutOfBoundsFieldsTogether() {
        val schema = """
            {"properties":{"edits":{"type":"array","minItems":2,"items":{
              "type":"object","required":["oldText"],"additionalProperties":false,
              "properties":{"oldText":{"type":"string"},"line":{"type":"integer","minimum":1}}
            }}}}
        """
        val message = failure(schema, """{"edits":[{"line":"0","a/b~":1}]}""")
        assertContains(message, "edits.0.oldText: missing")
        assertContains(message, "edits.0.line: expected >= 1")
        assertContains(message, "edits.0.a/b~: unknown field")
        assertContains(message, "edits: expected at least 2 items")
        assertContains(message, "\"line\": \"0\"")
    }

    @Test
    fun appliesMemberSchemasAndBoundsAfterConversion() {
        val schema = """
            {"type":"object","properties":{"tag":{"type":"string","minLength":2,"pattern":"^[a-z]"}},
             "patternProperties":{"^flag_":{"type":"boolean"}},
             "additionalProperties":{"type":"number","exclusiveMaximum":10}}
        """
        assertEquals(
            obj("""{"tag":"ok","flag_a":false,"weight":2.5}"""),
            validate(schema, """{"tag":"ok","flag_a":"0","weight":"2.5"}""")
        )
        val message = failure(schema, """{"tag":"9","weight":"10"}""")
        assertContains(message, "tag: expected at least 2 characters")
        assertContains(message, "tag: expected to match ^[a-z]")
        assertContains(message, "weight: expected < 10")
    }

    @Test
    fun resolvesEscapedPointersAndRecursesOnlyAsTheValueDescends() {
        val schema = """
            {"${'$'}defs":{"a/b~":{"type":"object","required":["id"],"properties":{
              "id":{"type":"integer"},"child":{"${'$'}ref":"#/${'$'}defs/a~1b~0"}
            }}}, "properties":{
              "node":{"${'$'}ref":"#/${'$'}defs/a~1b~0"},
              "missing":{"${'$'}ref":"#/definitions/missing"},
              "external":{"${'$'}ref":"other.json"}
            }}
        """
        assertEquals(
            obj("""{"node":{"id":1,"child":{"id":2}}}"""),
            validate(schema, """{"node":{"id":"1","child":{"id":"2"}}}""")
        )
        val message = failure(schema, """{"node":{"id":1,"child":{}},"missing":null,"external":1}""")
        assertContains(message, "node.child.id: missing")
        assertContains(message, "missing: unresolved reference #/definitions/missing")
        assertContains(message, "external: unresolved reference other.json")
        assertContains(failure("""{"${'$'}ref":"#"}""", "{}"), "root:")
    }

    @Test
    fun recursiveArrayUnionStopsWrappingAnInvalidScalar() {
        val schema = required("""
            {"anyOf":[{"type":"number"},{"type":"array","items":{"${'$'}ref":"#/properties/value"}}]}
        """)
        assertEquals(obj("""{"value":[1,[2]]}"""), validate(schema, """{"value":["1",["2"]]}"""))
        assertContains(failure(schema, """{"value":{}}"""), "value:")
    }

    @Test
    fun preservesMatchingArmsAndChecksTheWholeUnionAfterConversion() {
        val union = required("""{"anyOf":[{"type":"integer"},{"type":"string"}]}""")
        assertEquals(obj("""{"value":"2"}"""), validate(union, """{"value":"2"}"""))
        val nullable = required("""{"oneOf":[{"type":"number"},{"type":"null"}]}""")
        assertEquals(obj("""{"value":42}"""), validate(nullable, """{"value":"42"}"""))
        assertEquals(obj("""{"value":null}"""), validate(nullable, """{"value":null}"""))
        val ambiguous = required("""{"oneOf":[{"type":"integer"},{"type":"number"}]}""")
        assertContains(failure(ambiguous, """{"value":1}"""), "value: matches more than one alternative")
    }

    @Test
    fun checksAllConstraintsOnTheFinalValue() {
        val schema = """
            {"allOf":[{"properties":{"mode":{"enum":["read","write"]},"version":{"const":2}}},
                      {"properties":{"limit":{"type":"integer","maximum":5}}}]}
        """
        assertEquals(obj("""{"version":2,"limit":5}"""), validate(schema, """{"version":"2","limit":"5.9"}"""))
        val message = failure(schema, """{"mode":"erase","version":3,"limit":"6"}""")
        assertContains(message, """mode: expected one of ["read","write"]""")
        assertContains(message, "version: expected 2")
        assertContains(message, "limit: expected <= 5")
    }
}
