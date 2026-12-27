package cc.unitmesh.autodev.coding.resources

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class Frontmatter(val frontmatter: JsonObject, val body: String) {
    internal fun string(key: String): String? =
        (frontmatter[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}

private fun invalid(line: Int, column: Int, message: String): Nothing =
    throw IllegalArgumentException("$message at line $line, column $column")

private val keyValue = Regex("""([A-Za-z0-9_.-]+):(?:[ \t]+(.*))?""")
private val inlineComment = Regex("""(?:^|[ \t]+)#.*""")
private val nestedColon = Regex(""":(?:\s|$)""")
private val blockMarkers = setOf("|", ">", "|-", ">-", "|+", ">+")
private val resourceKeys = setOf("description", "name", "argument-hint", "disable-model-invocation")

/** Markdown metadata only. No YAML tag resolution, object construction or alias expansion. */
fun parseFrontmatter(content: String): Frontmatter {
    val text = content.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
    val end = if (text.startsWith("---")) text.indexOf("\n---", 3) else -1
    if (end < 0) return Frontmatter(JsonObject(emptyMap()), text)
    val body = text.substring(end + 4).trim()
    val lines = text.substring(minOf(4, end), end).split('\n')
    val fields = mutableMapOf<String, JsonElement>()
    var index = 0
    while (index < lines.size) {
        val line = lines[index++]
        if (line.isBlank() || line.trimStart().startsWith('#')) continue
        val entry = keyValue.matchEntire(line) ?: invalid(index, 1, "Expected a frontmatter key")
        val key = entry.groupValues[1]
        if (key in fields) invalid(index, 1, "Duplicate key $key")
        val raw = entry.groupValues[2].trimEnd()
        val column = line.indexOf(':') + 2 + line.substringAfter(':').takeWhile { it.isWhitespace() }.length
        val marker = raw.replace(inlineComment, "").trimEnd()
        if (marker in blockMarkers) {
            val start = index
            while (index < lines.size && (lines[index].isBlank() || lines[index].startsWith(' '))) index++
            fields[key] = JsonPrimitive(block(lines.subList(start, index), marker))
        } else if (marker.isEmpty() && key !in resourceKeys) {
            // Nested metadata on unrelated keys is opaque to the loader.
            while (index < lines.size && (lines[index].isBlank() || lines[index].startsWith(' '))) index++
            fields[key] = JsonNull
        } else {
            fields[key] = scalar(raw, index, column)
        }
    }
    return Frontmatter(JsonObject(fields), body)
}

private fun block(lines: List<String>, marker: String): String {
    val indent = lines.firstOrNull { it.isNotBlank() }?.takeWhile { it == ' ' }?.length ?: return ""
    val value = buildString {
        for ((i, line) in lines.withIndex()) {
            val next = lines.getOrNull(i + 1)
            append(line.drop(indent))
            when {
                marker.first() == '|' || next == null || line.isBlank() -> append('\n')
                next.isBlank() -> Unit
                line.getOrNull(indent) == ' ' || next.getOrNull(indent) == ' ' -> append('\n')
                else -> append(' ')
            }
        }
    }
    return when (marker.last()) {
        '-' -> value.trimEnd('\n')
        '+' -> value
        else -> value.trimEnd('\n') + "\n"
    }
}

private fun scalar(raw: String, line: Int, column: Int): JsonElement {
    if (raw.startsWith('"') || raw.startsWith('\'')) {
        val quote = raw.first()
        var i = 1
        while (i < raw.length) {
            if (quote == '"' && raw[i] == '\\' || quote == '\'' && raw.startsWith("''", i)) {
                i += 2
            } else if (raw[i] == quote) {
                val tail = raw.substring(i + 1).trimStart()
                if (tail.isNotEmpty() && !tail.startsWith('#')) invalid(line, column + i + 1, "Unexpected text")
                if (quote == '\'') return JsonPrimitive(raw.substring(1, i).replace("''", "'"))
                return try {
                    Json.parseToJsonElement(raw.take(i + 1))
                } catch (_: IllegalArgumentException) {
                    invalid(line, column, "Invalid quoted string")
                }
            } else i++
        }
        invalid(line, column + raw.length, "Unterminated quote")
    }
    val value = raw.replace(inlineComment, "").trimEnd()
    if (value.startsWith('[') || value.startsWith('{')) {
        return try {
            Json.parseToJsonElement(value)
        } catch (_: IllegalArgumentException) {
            invalid(line, column + value.length, "Invalid or unsupported flow collection")
        }
    }
    if (value.isNotEmpty() && value.first() in "&*!|>") invalid(line, column, "Unsupported YAML syntax")
    if (nestedColon.containsMatchIn(value)) invalid(line, column, "Nested mappings are not allowed in compact mappings")
    return when (value.lowercase()) {
        "", "~", "null" -> JsonNull
        "true", "false" -> JsonPrimitive(value.lowercase() == "true")
        else -> value.toLongOrNull()?.let { JsonPrimitive(it) }
            ?: value.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { JsonPrimitive(it) }
            ?: JsonPrimitive(value)
    }
}

fun stripFrontmatter(content: String): String = parseFrontmatter(content).body
