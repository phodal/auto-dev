package cc.unitmesh.autodev.schema

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class SchemaAliasTest {
    private fun json(text: String) = Json.parseToJsonElement(text)

    private fun shared(item: JsonElement, required: Boolean = false) = buildJsonObject {
        put("type", JsonPrimitive("object"))
        put("properties", JsonObject(mapOf("a" to item, "b" to schemaGraphReference("#/properties/a"))))
        if (required) put("required", json("""["a","b"]"""))
    }

    @Test
    fun generatedAliasWalksOptionalMembersInBothDrafts() {
        val number = json("""{"type":"number"}""")
        val nested = json("""{"type":"object","properties":{"x":{"type":"number"}}}""")
        val input = json("""{"a":null,"b":null}""")
        for (draft in listOf("7", "2020-12")) {
            assertEquals(json("{}"), CompiledSchema(shared(number), draft).coerce(input))
            assertEquals(json("""{"a":0,"b":0}"""), CompiledSchema(shared(number, true), draft).coerce(input))
            assertEquals(
                json("""{"a":{},"b":{}}"""),
                CompiledSchema(shared(nested), draft).coerce(json("""{"a":{"x":null},"b":{"x":null}}""")),
            )
        }
    }

    @Test
    fun explicitReferencesCannotBeMarkedByUserJson() {
        val explicit = json(schemaGraphReference("#/properties/a").toString())
        val number = json("""{"type":"number"}""")
        val schema = buildJsonObject {
            put("type", JsonPrimitive("object"))
            put("properties", JsonObject(mapOf("a" to number, "b" to explicit)))
        }
        assertEquals(json("""{"b":0}"""), CompiledSchema(schema).coerce(json("""{"a":null,"b":null}""")))
    }
}
