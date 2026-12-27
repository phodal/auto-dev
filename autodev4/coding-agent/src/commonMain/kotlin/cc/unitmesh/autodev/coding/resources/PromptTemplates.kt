package cc.unitmesh.autodev.coding.resources

data class PromptTemplate(
    val name: String,
    val content: String,
    val description: String = "",
    val argumentHint: String? = null,
    val filePath: String = "",
    val sourceInfo: SourceInfo = SourceInfo(filePath),
)

fun parseCommandArgs(input: String): List<String> = buildList {
    var i = 0
    while (i < input.length) {
        if (input[i].isWhitespace()) {
            i++
            continue
        }
        val token = StringBuilder()
        val quote = input[i]
        if (quote == '"' || quote == '\'') {
            val start = i++
            while (i < input.length && input[i] != quote) {
                if (input[i] == '\\' && input.getOrNull(i + 1) == quote) i++
                token.append(input[i++])
            }
            if (i == input.length) {
                // Re-read an unmatched opener and any escapes as ordinary text.
                i = start
                token.clear()
            } else i++
        }
        while (i < input.length && !input[i].isWhitespace()) token.append(input[i++])
        add(token.toString())
    }
}

private val placeholder = Regex("""\$(?:\{([0-9]+|@|ARGUMENTS):-([^}]*)\}|\{@:([0-9]+)(?::([0-9]+))?\}|([0-9]+|@|ARGUMENTS))""")

fun substituteArgs(content: String, args: List<String>): String {
    val all = args.joinToString(" ")
    // Only scan the template. Replacements and defaults can themselves contain placeholders.
    return placeholder.replace(content) { match ->
        val (target, fallback, offset, length, simple) = match.destructured
        if (offset.isNotEmpty()) {
            val start = ((offset.toIntOrNull() ?: Int.MAX_VALUE) - 1).coerceIn(0, args.size)
            val count = minOf(length.toIntOrNull() ?: args.size, args.size - start)
            args.subList(start, start + count).joinToString(" ")
        } else {
            val key = target.ifEmpty { simple }
            val value = when (key) {
                "@", "ARGUMENTS" -> all
                else -> args.getOrNull((key.toIntOrNull() ?: 0) - 1).orEmpty()
            }
            value.ifEmpty { fallback }
        }
    }
}

fun expandPromptTemplate(text: String, templates: List<PromptTemplate>): String {
    if (!text.startsWith('/')) return text
    val end = text.indexOfFirst { it.isWhitespace() }.let { if (it < 0) text.length else it }
    if (end <= 1) return text
    val name = text.substring(1, end)
    val template = templates.firstOrNull { it.name == name } ?: return text
    return substituteArgs(template.content, parseCommandArgs(text.substring(end)))
}
