package cc.unitmesh.autodev.coding.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

private const val delimiters = " \t\r\n{}[],:"
private val literal = Regex("""true|false|null|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")

// The tree decoder checks structure and escapes, but accepts arbitrary bare
// primitives and raw control characters. Check the source before duplicate
// keys can hide a bad value. Never round-trip numbers through Double.
private fun hasJsonTokens(line: String): Boolean {
    var i = 0
    while (i < line.length) {
        when (line[i]) {
            in delimiters -> i++
            '"' -> {
                i++
                while (i < line.length) {
                    val c = line[i++]
                    if (c == '"') break
                    if (c < ' ') return false
                    if (c == '\\') {
                        if (i == line.length || line[i] !in "\"\\/bfnrtu") return false
                        i++
                    }
                }
            }
            else -> {
                val start = i
                while (i < line.length && line[i] !in delimiters) i++
                if (!literal.matches(line.substring(start, i))) return false
            }
        }
    }
    return true
}

internal fun parseSessionLine(line: String): JsonObject? {
    if (line.firstOrNull { it !in " \t\r\n" } != '{' || !hasJsonTokens(line)) return null
    return try {
        Json.parseToJsonElement(line) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }
}
