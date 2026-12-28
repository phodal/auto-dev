package cc.unitmesh.autodev.schema

import kotlinx.serialization.json.JsonElement

/** One failed keyword at a JSON Pointer (`""` for the root value). */
data class SchemaViolation(val path: String, val keyword: String, val message: String)

/**
 * Strict JSON Schema validator for drafts 2020-12 and 7.
 * [format] is an assertion when given; otherwise `format` is an annotation.
 */
class CompiledSchema(
    schema: JsonElement,
    draft: String = "2020-12",
    schemas: Map<String, JsonElement> = emptyMap(),
    format: ((String, String) -> Boolean)? = null,
    unresolvedRefs: String = "throw",
    matches: (String, String) -> Boolean = { pattern, input -> Regex(pattern).containsMatchIn(input) },
) {
    private val engine: ToolSchema

    init {
        require(draft == "2020-12" || draft == "7") { "draft must be 2020-12 or 7" }
        require(unresolvedRefs == "throw" || unresolvedRefs == "reject") {
            "unresolvedRefs must be throw or reject"
        }
        val draft7 = draft == "7"
        val index = SchemaIndex(schema, schemas, draft7)
        engine = ToolSchema(index, matches, draft7, format, toolMode = false)
        engine.prepare(schema, throwUnresolved = unresolvedRefs == "throw")
    }

    fun check(value: JsonElement): Boolean = engine.evaluation().violations(value).isEmpty()

    fun errors(value: JsonElement): List<SchemaViolation> = engine.evaluation().violations(value)

    /** Apply only the value-conversion pass. Does not drop optional nulls. */
    fun convertOnly(value: JsonElement): JsonElement = engine.evaluation().convertOnly(value)

    fun coerce(value: JsonElement): JsonElement = engine.evaluation().convertRoot(value)
}
