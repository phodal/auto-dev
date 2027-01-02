package cc.unitmesh.autodev.platform

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Parse the YAML subset used by agent configs: maps, lists, and scalar values. */
internal fun parseYaml(source: String): JsonElement {
    val lines = source.lineSequence()
        .map { stripYamlComment(it).trimEnd() }
        .filter { it.isNotBlank() }
        .map { YamlLine(indentOf(it), it.trim()) }
        .toList()
    if (lines.isEmpty()) return JsonObject(emptyMap())
    val (value, next) = parseYamlBlock(lines, 0, lines.first().indent)
    require(next == lines.size) { "Unexpected YAML content at line ${next + 1}" }
    return value
}

private data class YamlLine(val indent: Int, val text: String)

private fun indentOf(line: String): Int {
    var count = 0
    for (ch in line) {
        when (ch) {
            ' ' -> count++
            '\t' -> count += 2
            else -> break
        }
    }
    return count
}

private fun stripYamlComment(line: String): String {
    var quote: Char? = null
    var escaped = false
    for (index in line.indices) {
        val ch = line[index]
        if (quote != null) {
            if (quote == '"' && ch == '\\' && !escaped) {
                escaped = true
                continue
            }
            if (ch == quote && !escaped) quote = null
            escaped = false
            continue
        }
        if (ch == '"' || ch == '\'') {
            quote = ch
            continue
        }
        if (ch == '#' && (index == 0 || line[index - 1].isWhitespace())) {
            return line.substring(0, index)
        }
    }
    return line
}

private fun parseYamlBlock(lines: List<YamlLine>, start: Int, indent: Int): Pair<JsonElement, Int> {
    val first = lines[start]
    require(first.indent == indent) { "Invalid YAML indentation" }
    return if (first.text.startsWith("- ") || first.text == "-") {
        parseYamlList(lines, start, indent)
    } else {
        parseYamlMap(lines, start, indent)
    }
}

private fun parseYamlMap(lines: List<YamlLine>, start: Int, indent: Int): Pair<JsonObject, Int> {
    val values = linkedMapOf<String, JsonElement>()
    var index = start
    while (index < lines.size) {
        val line = lines[index]
        if (line.indent < indent) break
        require(line.indent == indent) { "Invalid YAML map indentation" }
        require(!line.text.startsWith("- ") && line.text != "-") { "YAML map entry expected" }
        val colon = splitYamlKey(line.text)
        val key = colon.first
        val rest = colon.second
        index++
        values[key] = if (rest.isNotEmpty()) {
            parseYamlScalar(rest)
        } else if (index < lines.size && lines[index].indent > indent) {
            val nested = parseYamlBlock(lines, index, lines[index].indent)
            index = nested.second
            nested.first
        } else {
            JsonNull
        }
    }
    return JsonObject(values) to index
}

private fun parseYamlList(lines: List<YamlLine>, start: Int, indent: Int): Pair<JsonArray, Int> {
    val values = mutableListOf<JsonElement>()
    var index = start
    while (index < lines.size) {
        val line = lines[index]
        if (line.indent < indent) break
        require(line.indent == indent) { "Invalid YAML list indentation" }
        require(line.text.startsWith("- ") || line.text == "-") { "YAML list entry expected" }
        val rest = if (line.text == "-") "" else line.text.removePrefix("- ").trim()
        index++
        values += when {
            rest.isEmpty() && index < lines.size && lines[index].indent > indent -> {
                val nested = parseYamlBlock(lines, index, lines[index].indent)
                index = nested.second
                nested.first
            }
            rest.isEmpty() -> JsonNull
            looksLikeYamlMapEntry(rest) -> {
                val nestedLines = mutableListOf(YamlLine(indent + 2, rest))
                while (index < lines.size && lines[index].indent > indent) {
                    nestedLines += lines[index]
                    index++
                }
                parseYamlMap(nestedLines, 0, indent + 2).first
            }
            else -> parseYamlScalar(rest)
        }
    }
    return JsonArray(values) to index
}

private fun looksLikeYamlMapEntry(text: String): Boolean {
    val colon = indexOfUnquotedColon(text)
    return colon > 0 && (colon == text.lastIndex || text[colon + 1].isWhitespace())
}

private fun splitYamlKey(text: String): Pair<String, String> {
    val colon = indexOfUnquotedColon(text)
    require(colon > 0) { "YAML key is required" }
    val key = unquoteYaml(text.substring(0, colon).trim())
    val rest = if (colon == text.lastIndex) "" else text.substring(colon + 1).trim()
    return key to rest
}

private fun indexOfUnquotedColon(text: String): Int {
    var quote: Char? = null
    var escaped = false
    for (index in text.indices) {
        val ch = text[index]
        if (quote != null) {
            if (quote == '"' && ch == '\\' && !escaped) {
                escaped = true
                continue
            }
            if (ch == quote && !escaped) quote = null
            escaped = false
            continue
        }
        if (ch == '"' || ch == '\'') {
            quote = ch
            continue
        }
        if (ch == ':') return index
    }
    return -1
}

private fun parseYamlScalar(raw: String): JsonElement {
    val value = raw.trim()
    if (value.startsWith("{") || value.startsWith("[")) return parseYamlFlow(value)
    if (value == "~" || value.equals("null", true)) return JsonNull
    if (value.equals("true", true)) return JsonPrimitive(true)
    if (value.equals("false", true)) return JsonPrimitive(false)
    if ((value.startsWith('"') && value.endsWith('"')) || (value.startsWith('\'') && value.endsWith('\''))) {
        return JsonPrimitive(unquoteYaml(value))
    }
    value.toLongOrNull()?.let { return JsonPrimitive(it) }
    value.toDoubleOrNull()?.let { return JsonPrimitive(it) }
    return JsonPrimitive(value)
}

private fun parseYamlFlow(raw: String): JsonElement {
    val parser = YamlFlowParser(raw)
    val value = parser.parseValue()
    parser.skipSpace()
    require(parser.done()) { "Unexpected YAML flow content" }
    return value
}

private class YamlFlowParser(private val text: String) {
    private var index = 0
    fun done() = index >= text.length
    fun skipSpace() { while (index < text.length && text[index].isWhitespace()) index++ }
    fun parseValue(): JsonElement {
        skipSpace()
        require(index < text.length) { "YAML flow value is required" }
        return when (text[index]) {
            '{' -> parseMap()
            '[' -> parseList()
            '"', '\'' -> JsonPrimitive(parseQuoted())
            else -> parsePlain()
        }
    }
    private fun parseMap(): JsonObject {
        index++
        val values = linkedMapOf<String, JsonElement>()
        skipSpace()
        if (index < text.length && text[index] == '}') { index++; return JsonObject(values) }
        while (true) {
            skipSpace()
            val key = if (index < text.length && (text[index] == '"' || text[index] == '\'')) parseQuoted() else parsePlainKey()
            skipSpace()
            require(index < text.length && text[index] == ':') { "YAML flow map entry expected" }
            index++
            values[key] = parseValue()
            skipSpace()
            if (index < text.length && text[index] == ',') { index++; continue }
            require(index < text.length && text[index] == '}') { "YAML flow map is not closed" }
            index++
            return JsonObject(values)
        }
    }
    private fun parseList(): JsonArray {
        index++
        val values = mutableListOf<JsonElement>()
        skipSpace()
        if (index < text.length && text[index] == ']') { index++; return JsonArray(values) }
        while (true) {
            values += parseValue()
            skipSpace()
            if (index < text.length && text[index] == ',') { index++; continue }
            require(index < text.length && text[index] == ']') { "YAML flow list is not closed" }
            index++
            return JsonArray(values)
        }
    }
    private fun parseQuoted(): String {
        val quote = text[index++]
        val out = StringBuilder()
        while (index < text.length) {
            val ch = text[index++]
            if (quote == '\'' ) {
                if (ch == '\'') {
                    if (index < text.length && text[index] == '\'') { out.append('\''); index++; continue }
                    return out.toString()
                }
                out.append(ch)
            } else {
                if (ch == '"') return out.toString()
                if (ch == '\\') {
                    require(index < text.length) { "YAML escape is incomplete" }
                    out.append(decodeEscape(text[index++]))
                } else out.append(ch)
            }
        }
        throw IllegalArgumentException("YAML quoted value is not closed")
    }
    private fun parsePlainKey(): String {
        val start = index
        while (index < text.length && text[index] != ':' && text[index] != ',' && text[index] != '}' && !text[index].isWhitespace()) index++
        require(index > start) { "YAML flow key is required" }
        return text.substring(start, index)
    }
    private fun parsePlain(): JsonElement {
        val start = index
        while (index < text.length && text[index] != ',' && text[index] != '}' && text[index] != ']') index++
        return parseYamlScalar(text.substring(start, index).trim())
    }
}

private fun decodeEscape(ch: Char): Char = when (ch) {
    '\\', '"', '/' -> ch
    'n' -> '\n'
    't' -> '\t'
    'r' -> '\r'
    else -> throw IllegalArgumentException("Unsupported YAML escape")
}

private fun unquoteYaml(value: String): String {
    if (value.length >= 2 && value.startsWith('\'') && value.endsWith('\'')) {
        return value.substring(1, value.lastIndex).replace("''", "'")
    }
    if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) {
        val inner = value.substring(1, value.lastIndex)
        val out = StringBuilder()
        var index = 0
        while (index < inner.length) {
            val ch = inner[index++]
            if (ch == '\\') {
                require(index < inner.length) { "YAML escape is incomplete" }
                out.append(decodeEscape(inner[index++]))
            } else out.append(ch)
        }
        return out.toString()
    }
    return value
}
