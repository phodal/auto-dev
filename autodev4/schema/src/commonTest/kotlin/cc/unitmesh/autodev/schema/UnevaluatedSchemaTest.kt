package cc.unitmesh.autodev.schema

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UnevaluatedSchemaTest {
    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun compiled(schema: String) = CompiledSchema(json(schema))

    private fun check(schema: String, data: String) = compiled(schema).check(json(data))

    @Test
    fun collectsAnnotationsFromComposition() {
        val nested = """
            {"prefixItems":[{"type":"string"}],
             "allOf":[{"prefixItems":[true,{"type":"number"}]}],
             "unevaluatedItems":false}
        """
        assertTrue(check(nested, """["a",1]"""))
        assertFalse(check(nested, """["a",1,true]"""))

        val anyOf = """
            {"prefixItems":[{"const":"x"}],
             "anyOf":[
               {"prefixItems":[true,{"const":"y"}]},
               {"prefixItems":[true,true,{"const":"z"}]}
             ],
             "unevaluatedItems":false}
        """
        assertTrue(check(anyOf, """["x","y"]"""))
        assertTrue(check(anyOf, """["x","y","z"]"""))
        assertFalse(check(anyOf, """["x","y","z",0]"""))

        val oneOf = """
            {"properties":{"k":{"type":"string"}},
             "oneOf":[
               {"properties":{"p":{"const":"p"}},"required":["p"]},
               {"properties":{"q":{"const":"q"}},"required":["q"]}
             ],
             "unevaluatedProperties":false}
        """
        assertTrue(check(oneOf, """{"k":"k","p":"p"}"""))
        assertFalse(check(oneOf, """{"k":"k","p":"p","extra":1}"""))
    }

    @Test
    fun ignoresAnnotationsFromFailedBranches() {
        val schema = """
            {"anyOf":[
               {"properties":{"a":{"type":"string"}},"required":["a"]},
               {"properties":{"b":true}}
             ],
             "unevaluatedProperties":false}
        """
        assertTrue(check(schema, """{"b":1}"""))
        assertFalse(check(schema, """{"a":1,"b":2}"""))
        assertFalse(check(
            """{"allOf":[{"prefixItems":[true]},{"unevaluatedItems":false}]}""",
            "[1]",
        ))
        assertFalse(check(
            """{"properties":{"foo":{"properties":{"bar":{"type":"string"}},"unevaluatedProperties":false}},
               "anyOf":[{"properties":{"foo":{"properties":{"baz":{"type":"string"}}}}}]}""",
            """{"foo":{"bar":"x","baz":"y"}}""",
        ))
    }

    @Test
    fun collectsAnnotationsFromRefsAndConditionals() {
        val ref = """
            {"${'$'}ref":"#/${'$'}defs/tail","prefixItems":[{"type":"string"}],
             "unevaluatedItems":false,
             "${'$'}defs":{"tail":{"prefixItems":[true,{"type":"string"}]}}}
        """
        assertTrue(check(ref, """["a","b"]"""))
        assertFalse(check(ref, """["a","b","c"]"""))

        val dynamic = """
            {"${'$'}id":"https://example.com/dyn/derived","${'$'}ref":"./base",
             "${'$'}defs":{
               "derived":{"${'$'}dynamicAnchor":"addons","properties":{"bar":{"type":"string"}}},
               "base":{"${'$'}id":"./base","unevaluatedProperties":false,
                 "properties":{"foo":{"type":"string"}},"${'$'}dynamicRef":"#addons",
                 "${'$'}defs":{"fallback":{"${'$'}dynamicAnchor":"addons"}}}}}
        """
        assertTrue(check(dynamic, """{"foo":"a","bar":"b"}"""))
        assertFalse(check(dynamic, """{"foo":"a","bar":"b","baz":"c"}"""))

        val conditional = """
            {"if":{"properties":{"foo":{"const":"then"}},"required":["foo"]},
             "then":{"properties":{"bar":{"type":"string"}},"required":["bar"]},
             "else":{"properties":{"baz":{"type":"string"}},"required":["baz"]},
             "unevaluatedProperties":false}
        """
        assertTrue(check(conditional, """{"foo":"then","bar":"ok"}"""))
        assertFalse(check(conditional, """{"foo":"then","bar":"ok","baz":"no"}"""))
        assertTrue(check(conditional, """{"baz":"ok"}"""))

        val ifOnly = """{"if":{"patternProperties":{"^n":{"type":"number"}}},"unevaluatedProperties":false}"""
        assertTrue(check(ifOnly, """{"n1":1}"""))
        assertFalse(check(ifOnly, """{"x":1}"""))

        val ifItems = """{"if":{"prefixItems":[{"const":"a"}]},"unevaluatedItems":false}"""
        assertTrue(check(ifItems, """["a"]"""))
        assertFalse(check(ifItems, """["b"]"""))
    }

    @Test
    fun collectsContainsAndNestedUnevaluatedMarks() {
        val nestedContains = """
            {"allOf":[{"contains":{"multipleOf":2}},{"contains":{"multipleOf":3}}],
             "unevaluatedItems":{"multipleOf":5}}
        """
        assertTrue(check(nestedContains, "[2,3,4,5,6]"))
        assertFalse(check(nestedContains, "[2,3,4,7,8]"))

        val containsIf = """
            {"if":{"contains":{"const":"a"}},
             "then":{"if":{"contains":{"const":"b"}}},
             "unevaluatedItems":false}
        """
        assertTrue(check(containsIf, """["a","a"]"""))
        assertTrue(check(containsIf, """["a","b"]"""))
        assertFalse(check(containsIf, """["b","b"]"""))

        val nestedOpen = """
            {"properties":{"foo":{"type":"string"}},
             "allOf":[{"unevaluatedProperties":true}],
             "unevaluatedProperties":false}
        """
        assertTrue(check(nestedOpen, """{"foo":"a","bar":"b"}"""))

        val innerOpen = """
            {"allOf":[{"properties":{"foo":{"type":"string"}},"unevaluatedProperties":true}],
             "unevaluatedProperties":false}
        """
        assertTrue(check(innerOpen, """{"foo":"a","bar":"b"}"""))

        val nestedItems = """
            {"allOf":[{"prefixItems":[{"type":"string"}]},{"unevaluatedItems":true}],
             "unevaluatedItems":false}
        """
        assertTrue(check(nestedItems, """["a",1]"""))
    }

    @Test
    fun stopsOnRecursiveRefsAndKeepsLocalAnnotations() {
        val cyclic = """
            {"properties":{"n":{"${'$'}ref":"#"}},"unevaluatedProperties":false}
        """
        assertTrue(check(cyclic, """{"n":{"n":{}}}"""))
        assertFalse(check(cyclic, """{"n":{},"x":1}"""))

        val cycleItems = """
            {"${'$'}ref":"#/${'$'}defs/A","prefixItems":[{"type":"string"}],"unevaluatedItems":false,
             "${'$'}defs":{"A":{"${'$'}ref":"#/${'$'}defs/B"},"B":{"${'$'}ref":"#/${'$'}defs/A"}}}
        """
        // An unproductive reference loop must not silently grant a match, even with siblings.
        assertFalse(check(cycleItems, """["ok"]"""))
        assertFalse(check(cycleItems, """["ok",1]"""))

        val referencedItems = """
            {"${'$'}ref":"#/${'$'}defs/A","unevaluatedItems":false,
             "${'$'}defs":{"A":{"prefixItems":[{"type":"string"}]}}}
        """
        assertTrue(check(referencedItems, """["ok"]"""))
        assertFalse(check(referencedItems, """["ok",1]"""))
    }

    @Test fun rejectsReferencesThatNeverDescendIntoTheInput() {
        val value = json("1")
        for (draft in listOf("2020-12", "7")) {
            val schema = CompiledSchema(json("""{"${'$'}ref":"#"}"""), draft)
            assertFalse(schema.check(value))
            assertTrue(schema.errors(value).any { "cyclic reference" in it.message })
        }
        assertFalse(check("""{"${'$'}dynamicRef":"#"}""", "1"))
    }
}
