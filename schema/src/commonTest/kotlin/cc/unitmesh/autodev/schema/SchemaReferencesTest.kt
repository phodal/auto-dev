package cc.unitmesh.autodev.schema

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SchemaReferencesTest {
    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun compiled(
        schema: String,
        draft: String = "2020-12",
        schemas: Map<String, JsonElement> = emptyMap(),
    ) = CompiledSchema(json(schema), draft, schemas)

    @Test
    fun keepsDirectoryIdSlashWhenResolvingRemoteFolderRefs() {
        val remotes = mapOf(
            "https://example.com/api/nested/item.json" to json("""{"type":"integer"}"""),
            "https://example.com/api/folder/item.json" to json("""{"type":"integer"}"""),
            "https://example.com/api/inner/item.json" to json("""{"type":"integer"}"""),
        )
        val nested = compiled(
            """
            {"${'$'}id":"https://example.com/api/","items":{
              "${'$'}id":"nested/","items":{"${'$'}ref":"item.json"}}}
            """.trimIndent(),
            schemas = remotes,
        )
        assertTrue(nested.check(json("[[1]]")))
        assertFalse(nested.check(json("""[["a"]]""")))

        val folder = compiled(
            """
            {"${'$'}id":"https://example.com/api/root.json","type":"object",
             "properties":{"list":{"${'$'}ref":"folder/"}},
             "${'$'}defs":{"box":{"${'$'}id":"folder/","type":"array","items":{"${'$'}ref":"item.json"}}}}
            """.trimIndent(),
            schemas = remotes,
        )
        assertTrue(folder.check(json("""{"list":[1]}""")))
        assertFalse(folder.check(json("""{"list":["a"]}""")))

        val inner = compiled(
            """
            {"${'$'}id":"https://example.com/api/root.json","type":"object",
             "properties":{"list":{"${'$'}ref":"inner/#/${'$'}defs/row"}},
             "${'$'}defs":{"box":{"${'$'}id":"inner/","${'$'}defs":{
               "row":{"type":"array","items":{"${'$'}ref":"item.json"}}}}}}
            """.trimIndent(),
            schemas = remotes,
        )
        assertTrue(inner.check(json("""{"list":[1]}""")))
        assertFalse(inner.check(json("""{"list":["a"]}""")))
    }

    @Test
    fun draftSevenKeepsDirectoryIdSlashForRemoteFolderRefs() {
        val remotes = mapOf(
            "https://example.com/v7/nested/item.json" to json("""{"type":"integer"}"""),
        )
        val schema = compiled(
            """
            {"${'$'}id":"https://example.com/v7/","items":{
              "${'$'}id":"nested/","items":{"${'$'}ref":"item.json"}}}
            """.trimIndent(),
            draft = "7",
            schemas = remotes,
        )
        assertTrue(schema.check(json("[[2]]")))
        assertFalse(schema.check(json("""[["x"]]""")))
    }

    @Test
    fun dynamicRefUsesOuterAnchorWhenRefEntersDefsBelowResourceRoot() {
        val schema = compiled(
            """
            {"${'$'}id":"https://example.com/dyn/base","${'$'}ref":"first#/${'$'}defs/node",
             "${'$'}defs":{
               "first":{"${'$'}id":"first","${'$'}defs":{
                 "node":{"${'$'}ref":"second#/${'$'}defs/node"},
                 "len":{"maxLength":1}}},
               "second":{"${'$'}id":"second","${'$'}defs":{
                 "node":{"${'$'}ref":"third#/${'$'}defs/node"},
                 "len":{"${'$'}dynamicAnchor":"len","maxLength":2}}},
               "third":{"${'$'}id":"third","${'$'}defs":{
                 "node":{"${'$'}dynamicRef":"#len"},
                 "len":{"${'$'}dynamicAnchor":"len","maxLength":3}}}}}
            """.trimIndent()
        )
        assertTrue(schema.check(JsonPrimitive("hi")))
        assertFalse(schema.check(JsonPrimitive("hey")))
        assertTrue(schema.errors(JsonPrimitive("hey")).isNotEmpty())
    }
}
