package cc.unitmesh.autodev.schema

import kotlin.test.Test
import kotlin.test.assertEquals

class JsCompiledSchemaGraphTest {
    @Test
    fun sharedSchemaAliasesKeepOptionalNullRemoval() {
        val item = js("({ type: 'number' })")
        val properties = js("({ a: item, b: item })")
        val schema = js("({ type: 'object', properties: properties })")
        val validator = jsCompileSchema(schema, js("({ coerce: true })"))
        val result = validator.coerce(js("({ a: null, b: null })"))

        assertEquals(0, js("Object.keys(result).length") as Int)
    }

    @Test
    fun conversionAndGraftingPreserveSharedSubgraphs() {
        var shared = js("({ leaf: 'unchanged' })")
        repeat(18) {
            shared = js("({ left: shared, right: shared })")
        }
        val result = jsonToValue(valueToJson(shared))

        if (result.left !== result.right) error("Shared graph alias was not preserved")
    }

    @Test
    fun bareTypeChecksDoNotExpandSharedGraphs() {
        var shared = js("({ leaf: 'value' })")
        repeat(24) {
            shared = js("({ left: shared, right: shared })")
        }
        val validator = jsCompileSchema(js("({ type: 'object' })"))

        if (!validator.check(shared)) error("Expected an object")
    }

    @Test
    fun coerceGraftsSharedSubgraphsOnce() {
        var shared = js("({ leaf: 'unchanged' })")
        repeat(18) {
            shared = js("({ left: shared, right: shared })")
        }
        val schema = js("({ type: 'object', properties: { value: { type: 'number' } } })")
        val validator = jsCompileSchema(schema, js("({ coerce: true })"))
        val input = js("({ value: '1', graph: shared })")
        val result = validator.coerce(input)

        if (result.graph.left !== result.graph.right) error("Grafting expanded a shared graph")
    }
}
