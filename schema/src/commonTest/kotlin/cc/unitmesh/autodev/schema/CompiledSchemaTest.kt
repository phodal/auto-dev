package cc.unitmesh.autodev.schema

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CompiledSchemaTest {
    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun compiled(
        schema: String,
        draft: String = "2020-12",
        schemas: Map<String, JsonElement> = emptyMap(),
        format: ((String, String) -> Boolean)? = null,
        unresolvedRefs: String = "throw",
        matches: (String, String) -> Boolean = { pattern, input -> Regex(pattern).containsMatchIn(input) },
    ) = CompiledSchema(json(schema), draft, schemas, format, unresolvedRefs, matches)

    private fun violation(path: String, keyword: String, message: String) =
        SchemaViolation(path, keyword, message)

    @Test
    fun reportsPointerErrorsAndAcceptsValidObjects() {
        val read = compiled(
            """
            {"type":"object","properties":{"path":{"type":"string"},"offset":{"type":"integer","minimum":1}},
             "required":["path"],"additionalProperties":false}
            """.trimIndent()
        )
        assertEquals(
            listOf(
                violation("/path", "required", "missing"),
                violation("/offset", "minimum", "expected >= 1"),
                violation("/extra", "additionalProperties", "unknown field"),
            ),
            read.errors(json("""{"offset":0,"extra":true}""")),
        )
        assertTrue(read.check(json("""{"path":"a.ts"}""")))
        assertEquals(emptyList(), read.errors(json("""{"path":"a.ts"}""")))
        assertFalse(read.check(json("""{"path":"a.ts","offset":"1"}""")))
    }

    @Test
    fun reportsTaggedUnionEscapedPathsAndRefs() {
        val block = compiled(
            """
            {"anyOf":[
              {"type":"object","properties":{"kind":{"const":"text"},"text":{"type":"string"}},
               "required":["kind","text"],"additionalProperties":false},
              {"type":"object","properties":{"kind":{"const":"image"},"width":{"type":"integer","minimum":0}},
               "required":["kind","width"],"additionalProperties":false}
            ]}
            """.trimIndent()
        )
        val items = compiled("""{"type":"array","items":${blockSchema()}}""")
        assertEquals(
            listOf(violation("/1/width", "minimum", "expected >= 0")),
            items.errors(json("""[{"kind":"text","text":"a"},{"kind":"image","width":-1}]""")),
        )
        assertEquals(
            listOf(violation("/0/kind", "anyOf", """expected one of ["text","image"]""")),
            items.errors(json("""[{"kind":"video"}]""")),
        )
        val escaped = compiled("""{"type":"object","properties":{"a/b~c":{"type":"string"}}}""")
        assertEquals(
            listOf(violation("/a~1b~0c", "type", "expected string, got integer")),
            escaped.errors(json("""{"a/b~c":1}""")),
        )
        val refs = compiled(
            """
            {"${'$'}defs":{"point":{"type":"object","properties":{"x":{"type":"number"}},"required":["x"]}},
             "type":"array","items":{"${'$'}ref":"#/${'$'}defs/point"}}
            """.trimIndent()
        )
        assertEquals(
            listOf(violation("/1/x", "required", "missing")),
            refs.errors(json("""[{"x":1},{}]""")),
        )
    }

    @Test
    fun treatsFormatAsAnnotationUnlessACheckerIsGiven() {
        val schema = """{"type":"string","format":"email"}"""
        assertTrue(compiled(schema).check(JsonPrimitive("not an email")))
        val checked = compiled(schema, format = { name, value -> matchesFormat(name, value) })
        assertFalse(checked.check(JsonPrimitive("not an email")))
        assertTrue(checked.check(JsonPrimitive("a@example.com")))
        assertEquals(
            listOf(violation("", "format", "expected format email")),
            checked.errors(JsonPrimitive("not an email")),
        )
    }

    @Test
    fun resolvesExternalSchemasAndHonorsUnresolvedRefs() {
        val point = json("""{"type":"object","properties":{"x":{"type":"number"}},"required":["x"]}""")
        val remote = compiled(
            """{"${'$'}ref":"https://example.com/point.json"}""",
            schemas = mapOf("https://example.com/point.json" to point),
        )
        assertTrue(remote.check(json("""{"x":1}""")))
        assertFalse(remote.check(json("{}")))
        assertFailsWith<IllegalArgumentException> {
            compiled("""{"${'$'}ref":"https://example.com/missing.json"}""")
        }
        assertFailsWith<IllegalArgumentException> {
            compiled("""{"${'$'}ref":"#/${'$'}defs/missing"}""")
        }
        val dangling = compiled(
            """{"type":"object","properties":{"t":{"${'$'}ref":"#/definitions/Missing"}}}""",
            unresolvedRefs = "reject",
        )
        assertTrue(dangling.check(json("{}")))
        assertFalse(dangling.check(json("""{"t":1}""")))
        assertEquals(
            listOf(violation("/t", "${'$'}ref", "unresolved reference #/definitions/Missing")),
            dangling.errors(json("""{"t":1}""")),
        )
    }

    @Test
    fun appliesDraftSevenRefOverrideAndBooleanRoots() {
        val schema = """{"definitions":{"s":{"type":"string"}},"${'$'}ref":"#/definitions/s","maxLength":1}"""
        assertTrue(compiled(schema, draft = "7").check(JsonPrimitive("ab")))
        assertFalse(compiled(schema).check(JsonPrimitive("ab")))
        assertTrue(compiled("true").check(json("""{"foo":"bar"}""")))
        assertFalse(compiled("false").check(JsonPrimitive("1")))
        assertEquals(
            listOf(violation("", "false", "no value is allowed here")),
            compiled("false").errors(JsonPrimitive("1")),
        )
        assertTrue(compiled("""{"type":"integer"}""").check(json("1")))
        assertFalse(compiled("""{"type":"integer"}""").check(JsonPrimitive("1")))
        assertFailsWith<IllegalArgumentException> { compiled("""{"properties":{"a":1}}""") }
    }

    @Test
    fun checksRecursiveRelativeIdAndUnevaluatedKeywords() {
        val tree = compiled(
            """
            {"type":"object","properties":{"value":{"type":"number"},
             "children":{"type":"array","items":{"${'$'}ref":"#"}}},"required":["value"]}
            """.trimIndent()
        )
        assertTrue(tree.check(json("""{"value":1,"children":[{"value":2,"children":[{"value":3}]}]}""")))
        assertEquals(
            listOf(violation("/children/0/children/0/value", "required", "missing")),
            tree.errors(json("""{"value":1,"children":[{"value":2,"children":[{}]}]}""")),
        )
        val relative = compiled(
            """
            {"${'$'}id":"schemas/tool.json","type":"object",
             "properties":{"count":{"${'$'}ref":"#/${'$'}defs/count"}},"required":["count"],
             "${'$'}defs":{"count":{"type":"integer"}}}
            """.trimIndent(),
            unresolvedRefs = "reject",
        )
        assertTrue(relative.check(json("""{"count":2}""")))
        assertEquals(
            listOf(violation("/count", "type", "expected integer, got string")),
            relative.errors(json("""{"count":"a"}""")),
        )
        val closed = compiled(
            """
            {"${'$'}id":"schemas/tool.json","type":"object",
             "properties":{"count":{"${'$'}ref":"#/${'$'}defs/count"}},
             "${'$'}defs":{"count":{"type":"integer"}},"unevaluatedProperties":false}
            """.trimIndent(),
            unresolvedRefs = "reject",
        )
        assertEquals(
            listOf(violation("/extra", "unevaluatedProperties", "unknown field")),
            closed.errors(json("""{"count":2,"extra":1}""")),
        )
    }

    @Test
    fun matchesPiMessagesForEnumContainsAndSharedRefs() {
        val values = (0 until 30).joinToString(",") { "\"v$it\"" }
        val enumerated = compiled("""{"enum":[$values]}""")
        assertEquals(
            "expected one of [\"v0\",\"v1\",\"v2\",\"v3\",\"v4\",\"v5\",\"v6\",\"v7\",\"v8\",\"v9\",\"v10\",\"v11\",\"v12\",\"v13\",\"v14\",\"v15\",\"v16\",\"v17\",\"v18\",\"v19\", ... and 10 more]",
            enumerated.errors(JsonPrimitive("nope")).single().message,
        )
        assertEquals(
            "expected at least 1 matching item",
            compiled("""{"type":"array","contains":{"type":"number"}}""").errors(json("""["a"]""")).single().message,
        )
        val shared = compiled(
            """
            {"type":"object","properties":{"a":{"${'$'}ref":"#/${'$'}defs/P"},"b":{"${'$'}ref":"#/${'$'}defs/P"}},
             "${'$'}defs":{"P":{"type":"object","properties":{"n":{"type":"integer"}}}}}
            """.trimIndent()
        )
        assertEquals(
            listOf(
                violation("/a/n", "type", "expected integer, got string"),
                violation("/b/n", "type", "expected integer, got string"),
            ),
            shared.errors(json("""{"a":{"n":"x"},"b":{"n":"x"}}""")),
        )
        assertFalse(compiled("""{"uniqueItems":true}""").check(json("[1.0,1.00,1]")))
        assertTrue(compiled("""{"const":1}""").check(json("1.0")))
        assertTrue(compiled("""{"type":"integer"}""").check(json("1.0")))
    }

    @Test
    fun memoizesContainsChecksForDistinctEqualObjectsByIdentity() {
        val values = JsonArray(List(1024) { JsonObject(mapOf("v" to JsonPrimitive(1))) })
        val schema = compiled("""{"type":"array","contains":{"type":"object","properties":{"v":{"type":"number"}}}}""")
        assertTrue(schema.check(values))
    }

    @Test
    fun identityHashesAreStableForRepeatedLookups() {
        val first = JsonObject(mapOf("v" to JsonPrimitive(1)))
        val second = JsonObject(mapOf("v" to JsonPrimitive(1)))
        assertNotEquals(identityHash(first), identityHash(second))
        assertEquals(identityHash(first), identityHash(first))
    }

    @Test
    fun coercesWithoutChangingStrictCheckAndKeepsToolMessages() {
        val schema = compiled(
            """{"type":"object","properties":{"count":{"type":"number"},"tags":{"type":"array","items":{"type":"string"}}},
               "required":["count"]}""".trimIndent()
        )
        assertEquals(json("""{"count":42,"tags":["a"]}"""), schema.coerce(json("""{"count":"42","tags":"a"}""")))
        assertFalse(schema.check(json("""{"count":"42","tags":"a"}""")))
        val failed = assertFailsWith<IllegalArgumentException> {
            validateToolArguments(
                "echo",
                json("""{"type":"object","properties":{"value":{"type":"number"}},"required":["value"]}""")
                    as kotlinx.serialization.json.JsonObject,
                json("""{"value":"many"}""") as kotlinx.serialization.json.JsonObject,
            )
        }
        assertTrue(failed.message!!.contains("value: expected number, got string"))
        assertEquals(
            json("""{"n":2}"""),
            validateToolArguments(
                "echo",
                json("""{"properties":{"n":{"type":"integer"}}}""") as kotlinx.serialization.json.JsonObject,
                json("""{"n":"2"}""") as kotlinx.serialization.json.JsonObject,
            ),
        )
    }

    @Test
    fun usesCustomPatternMatchingAndDynamicAnchors() {
        val custom = compiled(
            """{"type":"string","pattern":"x"}""",
            matches = { _, input -> input == "ok" },
        )
        assertTrue(custom.check(JsonPrimitive("ok")))
        assertFalse(custom.check(JsonPrimitive("x")))
        val dynamic = compiled(
            """
            {"${'$'}id":"https://test.json-schema.org/typical-dynamic-resolution/root","${'$'}ref":"list",
             "${'$'}defs":{
               "foo":{"${'$'}dynamicAnchor":"items","type":"string"},
               "list":{"${'$'}id":"list","type":"array","items":{"${'$'}dynamicRef":"#items"},
                 "${'$'}defs":{"items":{"${'$'}dynamicAnchor":"items"}}}}}
            """.trimIndent()
        )
        assertTrue(dynamic.check(json("""["foo","bar"]""")))
        assertFalse(dynamic.check(json("""["foo",42]""")))
    }

    private fun blockSchema() = """
        {"anyOf":[
          {"type":"object","properties":{"kind":{"const":"text"},"text":{"type":"string"}},
           "required":["kind","text"],"additionalProperties":false},
          {"type":"object","properties":{"kind":{"const":"image"},"width":{"type":"integer","minimum":0}},
           "required":["kind","width"],"additionalProperties":false}
        ]}
    """.trimIndent()
}
