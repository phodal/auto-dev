package cc.unitmesh.autodev.schema

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DynamicRefScopeTest {
    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun compiled(schema: String) = CompiledSchema(json(schema))

    // A and B redeclare the same dynamic anchor with different bounds, then both
    // call C. C reaches $dynamicRef through an inner $ref, so a memo keyed only by
    // that inner reference would reuse the first caller's result.
    private val defs = """
        "${'$'}defs":{
          "A":{"${'$'}id":"https://example.com/dyn-bind/A","${'$'}ref":"C",
               "${'$'}defs":{"len":{"${'$'}dynamicAnchor":"len","maxLength":1}}},
          "B":{"${'$'}id":"https://example.com/dyn-bind/B","${'$'}ref":"C",
               "${'$'}defs":{"len":{"${'$'}dynamicAnchor":"len","maxLength":3}}},
          "C":{"${'$'}id":"https://example.com/dyn-bind/C","${'$'}ref":"#/${'$'}defs/node",
               "${'$'}defs":{"node":{"${'$'}dynamicRef":"#len"},
                            "len":{"${'$'}dynamicAnchor":"len","maxLength":10}}}}
    """

    @Test
    fun sameInnerRefKeepsEachCallersDynamicAnchor() {
        val allOfBA = compiled(
            """{"${'$'}id":"https://example.com/dyn-bind/root","allOf":[{"${'$'}ref":"B"},{"${'$'}ref":"A"}],$defs}"""
        )
        assertTrue(allOfBA.check(json("\"x\"")))
        assertFalse(allOfBA.check(json("\"xx\"")))

        val allOfAB = compiled(
            """{"${'$'}id":"https://example.com/dyn-bind/root","allOf":[{"${'$'}ref":"A"},{"${'$'}ref":"B"}],$defs}"""
        )
        assertTrue(allOfAB.check(json("\"x\"")))
        assertFalse(allOfAB.check(json("\"xx\"")))

        val anyOf = compiled(
            """{"${'$'}id":"https://example.com/dyn-bind/root","anyOf":[{"${'$'}ref":"A"},{"${'$'}ref":"B"}],$defs}"""
        )
        assertTrue(anyOf.check(json("\"xx\"")))
        assertFalse(anyOf.check(json("\"xxxx\"")))
    }

    @Test
    fun recursiveDynamicRefAndPlainCyclesStillTerminate() {
        val tree = compiled(
            """
            {"${'$'}id":"https://example.com/dyn-bind/tree","${'$'}dynamicAnchor":"node","type":"object",
             "properties":{"child":{"${'$'}dynamicRef":"#node"}}}
            """.trimIndent()
        )
        assertTrue(tree.check(json("""{"child":{"child":{}}}""")))
        assertFalse(tree.check(json("""{"child":1}""")))

        val self = compiled("""{"${'$'}ref":"#"}""")
        assertFalse(self.check(json("1")))
        assertTrue(self.errors(json("1")).any { "cyclic reference" in it.message })

        val mutual = compiled(
            """{"${'$'}defs":{"A":{"${'$'}ref":"#/${'$'}defs/B"},"B":{"${'$'}ref":"#/${'$'}defs/A"}},
                "${'$'}ref":"#/${'$'}defs/A"}"""
        )
        assertFalse(mutual.check(json("1")))
        assertTrue(mutual.errors(json("1")).any { "cyclic reference" in it.message })

        val resources = compiled(
            """
            {"${'$'}id":"https://example.com/cycle/root","${'$'}ref":"A",
             "${'$'}defs":{
               "A":{"${'$'}id":"https://example.com/cycle/A","${'$'}ref":"B"},
               "B":{"${'$'}id":"https://example.com/cycle/B","${'$'}ref":"A"}}}
            """.trimIndent()
        )
        assertFalse(resources.check(json("1")))
        assertTrue(resources.errors(json("1")).any { "cyclic reference" in it.message })
    }
}
