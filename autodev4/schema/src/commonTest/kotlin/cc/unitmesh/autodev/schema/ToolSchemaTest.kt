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

    @Test
    fun resolvesNestedIdsAnchorsAndRejectsCrossDocumentPointers() {
        val nested = """
            {"${'$'}id":"https://example.com/root.json","type":"object",
             "properties":{"inner":{"${'$'}id":"https://example.com/inner.json","type":"object",
               "${'$'}defs":{"X":{"type":"integer"}},"properties":{"n":{"${'$'}ref":"#/${'$'}defs/X"}}}},
             "${'$'}defs":{"Root":{"type":"integer"}}}
        """
        assertEquals(obj("""{"inner":{"n":3}}"""), validate(nested, """{"inner":{"n":"3"}}"""))
        assertContains(
            failure(
                """{"${'$'}id":"https://example.com/root.json","${'$'}defs":{"X":{"type":"integer"}},
                   "properties":{"inner":{"${'$'}id":"https://example.com/inner.json","type":"object",
                   "properties":{"n":{"${'$'}ref":"#/${'$'}defs/X"}}}}}""",
                """{"inner":{"n":"3"}}"""
            ),
            "inner.n: unresolved reference #/${'$'}defs/X"
        )
        assertEquals(
            obj("""{"n":3}"""),
            validate(
                """{"properties":{"n":{"${'$'}ref":"#count"}},"${'$'}defs":{"n":{"${'$'}anchor":"count","type":"integer"}}}""",
                """{"n":"3"}"""
            )
        )
        assertEquals(
            obj("""{"inner":{"n":8}}"""),
            validate(
                """{"${'$'}id":"https://example.com/root.json","type":"object",
                   "properties":{"inner":{"${'$'}id":"https://example.com/inner.json","type":"object",
                   "properties":{"n":{"${'$'}ref":"n.json"}}}},
                   "${'$'}defs":{"n":{"${'$'}id":"https://example.com/n.json","type":"integer"}}}""",
                """{"inner":{"n":"8"}}"""
            )
        )
    }

    @Test
    fun checksUnevaluatedMembersAndDoesNotCoerceDraftSevenAdditionalItems() {
        assertContains(
            failure(
                """{"properties":{"a":{"type":"array","prefixItems":[{"type":"string"}],"unevaluatedItems":false}}}""",
                """{"a":["x",1]}"""
            ),
            "a.1: unexpected item"
        )
        assertContains(
            failure(
                """{"properties":{"a":{"type":"string"}},"unevaluatedProperties":{"type":"integer"}}""",
                """{"a":"x","b":"3"}"""
            ),
            "b: expected integer, got string"
        )
        assertEquals(
            obj("""{"a":"x","b":3}"""),
            validate(
                """{"properties":{"a":{"type":"string"}},"unevaluatedProperties":{"type":"integer"}}""",
                """{"a":"x","b":3}"""
            )
        )
        assertContains(
            failure(
                """{"properties":{"p":{"type":"array","items":[{"type":"number"}],"additionalItems":{"type":"string"}}}}""",
                """{"p":["1",2]}"""
            ),
            "p.1: expected string, got integer"
        )
        // Optional null is dropped; defaults stay annotations and are not inserted.
        assertEquals(obj("{}"), validate("""{"properties":{"n":{"type":"integer","default":5}}}""", """{"n":null}"""))
        assertEquals(
            obj("""{"s":"x"}"""),
            validate("""{"properties":{"n":{"type":"integer","default":5},"s":{"type":"string"}}}""", """{"s":"x"}""")
        )
    }

    @Test
    fun appliesSiblingTypeAfterReferenceConversionAndDynamicAnchors() {
        // Pi's last coercion pass walks properties only when type explicitly includes object.
        assertContains(
            failure(
                """{"type":"object","properties":{"s":{"${'$'}ref":"#/${'$'}defs/S","type":"integer"}},"${'$'}defs":{"S":{"type":"string"}}}""",
                """{"s":4}"""
            ),
            "s: expected string, got integer"
        )
        assertContains(
            failure(
                """{"properties":{"s":{"${'$'}ref":"#/${'$'}defs/S","type":"integer"}},"${'$'}defs":{"S":{"type":"string"}}}""",
                """{"s":4}"""
            ),
            "s: expected integer, got string"
        )
        val dynamic = """
            {"${'$'}id":"https://example.com/root.json","${'$'}dynamicAnchor":"node","type":"object",
             "properties":{"count":{"${'$'}ref":"#/${'$'}defs/n"},"child":{"${'$'}dynamicRef":"#node"}},
             "${'$'}defs":{"n":{"type":"integer"}}}
        """
        assertEquals(
            obj("""{"count":2,"child":{"count":3}}"""),
            validate(dynamic, """{"count":2,"child":{"count":3}}""")
        )
        assertContains(failure(dynamic, """{"count":"2","child":{"count":"3"}}"""), "child: does not match the dynamically referenced schema")
    }

    @Test
    fun isolatesRelativeRefsAndBoundsUnevaluatedRefWalks() {
        val relative = """
            {"${'$'}id":"https://example.com/one/root.json","type":"object",
             "properties":{"n":{"${'$'}ref":"item.json"}},
             "${'$'}defs":{
               "one":{"${'$'}id":"https://example.com/one/item.json",
                      "allOf":[{"${'$'}id":"https://example.com/two/root.json","${'$'}ref":"item.json"}]},
               "two":{"${'$'}id":"https://example.com/two/item.json","type":"integer","minimum":0}}}
        """
        assertEquals(obj("""{"n":3}"""), validate(relative, """{"n":"3"}"""))
        assertContains(failure(relative, """{"n":-1}"""), "n: expected >= 0")

        val closedRef = """
            {"type":"object","${'$'}ref":"#/${'$'}defs/Closed","unevaluatedProperties":false,
             "${'$'}defs":{"Closed":{"type":"object","properties":{"a":{"type":"string"}}}}}
        """
        assertEquals(obj("""{"a":"x"}"""), validate(closedRef, """{"a":"x"}"""))
        assertContains(failure(closedRef, """{"a":"x","b":1}"""), "b: unknown field")

        val cycleProps = """
            {"type":"object","properties":{"node":{"type":"object","${'$'}ref":"#/${'$'}defs/B",
             "unevaluatedProperties":{"type":"boolean"}}},
             "${'$'}defs":{"A":{"${'$'}ref":"#/${'$'}defs/B","properties":{"a":{"type":"string"}}},
                         "B":{"${'$'}ref":"#/${'$'}defs/A"}}}
        """
        assertContains(failure(cycleProps, """{"node":{"a":"x","b":true}}"""), "node:")

        val cycleItems = """
            {"type":"object","properties":{"list":{"type":"array","${'$'}ref":"#/${'$'}defs/B",
             "prefixItems":[{"type":"string"}],"unevaluatedItems":{"type":"boolean"}}},
             "${'$'}defs":{"A":{"${'$'}ref":"#/${'$'}defs/B"},"B":{"${'$'}ref":"#/${'$'}defs/A"}}}
        """
        assertContains(failure(cycleItems, """{"list":["x",true]}"""), "list:")
    }
}
