package cc.unitmesh.autodev.context

/** Extract declaration spans used by lexical search. Names follow the enclosing scope. */
internal fun extractSymbols(path: String, lines: List<String>): List<SymbolSpan> {
    val lower = path.lowercase()
    return when {
        lower.endsWith(".rs") -> rustSymbols(path, lines)
        lower.endsWith(".py") -> pythonSymbols(path, lines)
        lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".cjs") ||
            lower.endsWith(".ts") || lower.endsWith(".tsx") || lower.endsWith(".jsx") -> jsSymbols(path, lines)
        lower.endsWith(".sql") -> sqlSymbols(path, lines)
        lower.endsWith(".yml") || lower.endsWith(".yaml") -> yamlSymbols(path, lines)
        else -> genericSymbols(path, lines)
    }
}

private data class Scope(val name: String, val depth: Int, val kind: String, val pending: Boolean = false)

private fun qualify(scopes: List<Scope>, name: String): String =
    (scopes.map { it.name } + name).joinToString("::")

private fun span(path: String, lines: List<String>, name: String, start: Int, end: Int, kind: String = "function"): SymbolSpan {
    val from = start.coerceIn(1, lines.size.coerceAtLeast(1))
    val to = end.coerceIn(from, lines.size.coerceAtLeast(from))
    val bare = name.substringAfterLast("::")
    val marked = lines.getOrNull(from - 2)?.contains("#[test") == true || lines.getOrNull(from - 1)?.contains("#[test") == true
    val isTest = marked || bare.startsWith("test_") || bare.endsWith("_test") || classify(path) == FileKind.TEST
    return SymbolSpan(name, path, from, to, lines.getOrNull(from - 1).orEmpty().trim(), bare, kind, isTest)
}

private fun rustSymbols(path: String, lines: List<String>): List<SymbolSpan> {
    val out = mutableListOf<SymbolSpan>()
    val scopes = mutableListOf<Scope>()
    var depth = 0
    var index = 0
    while (index < lines.size) {
        val raw = lines[index]
        if (raw.length > 2_000) {
            depth += braceDelta(raw, rust = true)
            index++
            continue
        }
        val stripped = raw.trim()
        val lineNo = index + 1
        val impl = IMPL.find(stripped)
        if (impl != null && (stripped.contains('{') || lines.getOrNull(index + 1)?.contains('{') == true)) {
            val typeName = impl.groupValues[1].substringAfterLast("::")
            scopes += Scope(typeName, depth + 1, "impl")
        }
        TYPE.find(stripped)?.let { match ->
            val name = match.groupValues[1]
            val end = if (stripped.contains('{')) blockEnd(lines, index, rust = true) else lineNo
            out += span(path, lines, qualify(scopes, name), lineNo, end, "type")
            if (stripped.contains('{') && braceDelta(stripped, rust = true) == 0 && stripped.contains('}')) {
                val owner = qualify(scopes, name)
                INLINE_FIELD.findAll(stripped.substringAfter('{').substringBeforeLast('}')).forEach { field ->
                    out += span(path, lines, "$owner::${field.groupValues[1]}", lineNo, lineNo, "field")
                }
            } else if (stripped.contains('{')) {
                scopes += Scope(name, depth + 1, "type")
            }
        }
        ENUM.find(stripped)?.let { match ->
            val name = match.groupValues[1]
            val end = blockEnd(lines, index, rust = true)
            out += span(path, lines, qualify(scopes, name), lineNo, end, "enum")
            scopes += Scope(name, depth + 1, "enum")
        }
        FN.find(stripped)?.let { match ->
            val name = match.groupValues[1]
            val end = functionEnd(lines, index)
            out += span(path, lines, qualify(scopes, name), lineNo, end)
            if (end > lineNo) scopes += Scope(name, depth + 1, "fn")
        }
        CONST.find(stripped)?.let { match ->
            val name = match.groupValues[1]
            out += span(path, lines, qualify(scopes, name), lineNo, statementEnd(lines, index), "constant")
        }
        ALIAS.find(stripped)?.let { match ->
            out += span(path, lines, qualify(scopes, match.groupValues[1]), lineNo, statementEnd(lines, index), "alias")
        }
        MACRO.find(stripped)?.let { match ->
            out += span(path, lines, qualify(scopes, match.groupValues[1]), lineNo, blockEnd(lines, index, rust = true), "macro")
        }
        val owner = scopes.lastOrNull()
        if (owner != null && depth == owner.depth && !stripped.startsWith("//") && !stripped.startsWith("#")) {
            if (owner.kind == "type" || owner.kind == "variant") {
                FIELD.find(stripped)?.let { match ->
                    out += span(path, lines, qualify(scopes, match.groupValues[1]), lineNo, lineNo, "field")
                }
                if (stripped.contains('{') && stripped.contains('}')) {
                    INLINE_FIELD.findAll(stripped.substringAfter('{').substringBefore('}')).forEach { match ->
                        out += span(path, lines, qualify(scopes, match.groupValues[1]), lineNo, lineNo, "field")
                    }
                }
            }
            if (owner.kind == "enum") {
                VARIANT.find(stripped)?.let { match ->
                    val name = match.groupValues[1]
                    val end = when {
                        stripped.contains('{') -> blockEnd(lines, index, rust = true)
                        stripped.contains('(') && !stripped.contains(')') -> statementEnd(lines, index)
                        else -> lineNo
                    }
                    out += span(path, lines, qualify(scopes, name), lineNo, end, "variant")
                    if (stripped.contains('{')) {
                        val variantScope = scopes + Scope(name, depth + 1, "variant")
                        if (braceDelta(stripped, rust = true) == 0 && stripped.contains('}')) {
                            INLINE_FIELD.findAll(stripped.substringAfter('{').substringBeforeLast('}')).forEach { field ->
                                out += span(path, lines, qualify(variantScope, field.groupValues[1]), lineNo, lineNo, "field")
                            }
                        } else {
                            scopes += Scope(name, depth + 1, "variant")
                        }
                    }
                }
            }
        }
        depth += braceDelta(raw, rust = true)
        while (scopes.isNotEmpty() && depth < scopes.last().depth) scopes.removeAt(scopes.lastIndex)
        index++
    }
    return out.distinctBy { Triple(it.name, it.start, it.end) }
}

private fun jsSymbols(path: String, lines: List<String>): List<SymbolSpan> {
    val out = mutableListOf<SymbolSpan>()
    val scopes = mutableListOf<Scope>()
    var depth = 0
    lines.forEachIndexed { index, raw ->
        if (raw.length > 2_000) {
            depth += braceDelta(raw, rust = false)
            return@forEachIndexed
        }
        val stripped = raw.trim()
        val klass = JS_CLASS.find(stripped)
        val handler = if (depth == 0 && raw.isNotEmpty() && !raw.first().isWhitespace()) JS_HANDLER.find(stripped) else null
        val declared = JS_FN.find(stripped)
        val assigned = JS_ASSIGN.find(stripped)
        val method = if (scopes.lastOrNull()?.kind == "type") JS_METHOD.find(stripped) else null
        val name = when {
            klass != null -> klass.groupValues[1]
            handler != null -> handler.groupValues[1]
            declared != null -> declared.groupValues[1].ifEmpty { declared.groupValues[2] }
            assigned != null -> assigned.groupValues[1]
            method != null -> method.groupValues[1]
            else -> ""
        }
        if (name.isNotEmpty() && name !in JS_SKIP) {
            val bodyBrace = bodyBrace(stripped)
            val end = if (bodyBrace) blockEnd(lines, index) else jsEnd(lines, index)
            val qualified = if (handler != null) name else qualify(scopes, name)
            val kind = if (klass != null) "type" else "function"
            out += span(path, lines, qualified, index + 1, end, kind)
            val block = klass != null || declared != null || method != null
            if (end > index + 1 || (block && !bodyBrace)) {
                scopes += Scope(name, depth + 1, if (klass != null) "type" else "fn", pending = block && !bodyBrace)
            }
        }
        depth += braceDelta(raw, rust = false)
        val opened = scopes.lastOrNull()
        if (opened?.pending == true && depth >= opened.depth) {
            scopes[scopes.lastIndex] = opened.copy(pending = false)
        }
        while (scopes.isNotEmpty() && !scopes.last().pending && depth < scopes.last().depth) scopes.removeAt(scopes.lastIndex)
    }
    return out
}

private fun pythonSymbols(path: String, lines: List<String>): List<SymbolSpan> {
    val out = mutableListOf<SymbolSpan>()
    val scopes = mutableListOf<Pair<String, Int>>()
    lines.forEachIndexed { index, raw ->
        if (raw.isBlank() || raw.trimStart().startsWith("#")) return@forEachIndexed
        val indent = raw.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
        while (scopes.isNotEmpty() && indent <= scopes.last().second) scopes.removeAt(scopes.lastIndex)
        val stripped = raw.trim()
        PY_CLASS.find(stripped)?.let { match ->
            val name = match.groupValues[1]
            out += span(path, lines, qualifyNames(scopes, name), index + 1, pythonEnd(lines, index, indent), "type")
            scopes += name to indent
        }
        PY_FN.find(stripped)?.let { match ->
            val name = match.groupValues[1]
            out += span(path, lines, qualifyNames(scopes, name), index + 1, pythonEnd(lines, index, indent))
            scopes += name to indent
        }
        PY_CONST.find(stripped)?.let { match ->
            if (indent == 0) out += span(path, lines, match.groupValues[1], index + 1, index + 1, "constant")
        }
    }
    return out
}

private fun qualifyNames(scopes: List<Pair<String, Int>>, name: String): String =
    (scopes.map { it.first } + name).joinToString("::")

private fun pythonEnd(lines: List<String>, start: Int, indent: Int): Int {
    var end = start + 1
    for (index in start + 1 until lines.size) {
        val raw = lines[index]
        if (raw.isBlank()) continue
        val current = raw.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
        if (current <= indent) break
        end = index + 1
    }
    return end
}

private fun sqlSymbols(path: String, lines: List<String>): List<SymbolSpan> {
    val out = mutableListOf<SymbolSpan>()
    lines.forEachIndexed { index, raw ->
        SQL.find(raw.trim())?.let { match ->
            val name = match.groupValues[1]
            out += span(path, lines, name, index + 1, sqlEnd(lines, index), "type")
        }
    }
    return out
}

private fun sqlEnd(lines: List<String>, start: Int): Int {
    var quote: Char? = null
    for (index in start until lines.size) {
        val line = lines[index]
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (quote != null) {
                if (c == quote) quote = null
            } else if (c == '-' && line.getOrNull(i + 1) == '-') {
                break
            } else if (c == '\'' || c == '"') {
                quote = c
            } else if (c == ';') {
                return index + 1
            }
            i++
        }
    }
    return start + 1
}

private fun bodyBrace(line: String): Boolean {
    val arrow = line.indexOf("=>")
    val brace = line.indexOf('{')
    if (brace < 0) return false
    if (arrow >= 0) return brace > arrow
    return true
}

private fun jsEnd(lines: List<String>, start: Int): Int {
    var depth = 0
    for (index in start until lines.size) {
        val line = lines[index]
        depth += jsDepth(line)
        val trimmed = line.trimEnd()
        if (bodyBrace(trimmed) && (trimmed.endsWith('{') || "=> {" in line || ") {" in line)) return blockEnd(lines, index)
        if (depth <= 0 && trimmed.endsWith(';')) return index + 1
        val next = lines.getOrNull(index + 1)?.trim().orEmpty()
        if (index > start && depth <= 0 && nextDeclaration(next)) return index + 1
        if (index == start && depth <= 0 && !trimmed.endsWith("=>") && !trimmed.endsWith(",") && nextDeclaration(next)) {
            return index + 1
        }
    }
    return start + 1
}

private fun nextDeclaration(line: String): Boolean =
    line.startsWith("function ") || line.startsWith("class ") || line.startsWith("const ") ||
        line.startsWith("let ") || line.startsWith("var ") || line.startsWith("export ") || line.startsWith("async ")

private fun jsDepth(line: String): Int {
    var depth = 0
    var quote: Char? = null
    var index = 0
    while (index < line.length) {
        val c = line[index]
        if (quote != null) {
            if (c == '\\') index++
            else if (c == quote) quote = null
        } else if (c == '/' && line.getOrNull(index + 1) == '/') {
            break
        } else when (c) {
            '"', '\'', '`' -> quote = c
            '(', '[', '{' -> depth++
            ')', ']', '}' -> depth--
        }
        index++
    }
    return depth
}

private fun yamlSymbols(path: String, lines: List<String>): List<SymbolSpan> {
    val out = mutableListOf<SymbolSpan>()
    lines.forEachIndexed { index, raw ->
        if (raw.startsWith(' ') || raw.startsWith('\t') || raw.isBlank() || raw.trimStart().startsWith("#")) return@forEachIndexed
        val key = raw.substringBefore(':').trim()
        if (key.isEmpty() || !raw.contains(':')) return@forEachIndexed
        var end = index + 1
        for (next in index + 1 until lines.size) {
            val line = lines[next]
            if (line.isBlank()) continue
            if (!line.startsWith(' ') && !line.startsWith('\t') && line.contains(':')) break
            end = next + 1
        }
        out += span(path, lines, "yaml.section.$key", index + 1, end, "section")
    }
    return out
}

private fun genericSymbols(path: String, lines: List<String>): List<SymbolSpan> {
    val starts = mutableListOf<Pair<Int, String>>()
    lines.forEachIndexed { index, line ->
        if (line.length > 2_000) return@forEachIndexed
        val match = GENERIC.find(line) ?: return@forEachIndexed
        val name = match.groupValues[1].ifEmpty { match.groupValues[2] }
        if (name.isNotEmpty()) starts += (index + 1) to name
    }
    return starts.mapIndexed { i, (start, name) ->
        val next = starts.getOrNull(i + 1)?.first ?: (lines.size + 1)
        val end = minOf(lines.size, maxOf(start, next - 1), start + 80)
        span(path, lines, name, start, end)
    }
}

private fun braceDelta(line: String, rust: Boolean): Int {
    var delta = 0
    var quote: Char? = null
    var index = 0
    while (index < line.length) {
        val c = line[index]
        if (quote != null) {
            if (c == '\\') index++
            else if (c == quote) quote = null
        } else if (c == '/' && line.getOrNull(index + 1) == '/') {
            break
        } else if (rust && c == '\'' && line.getOrNull(index + 1)?.let { it.isLetter() || it == '_' } == true) {
            // Rust lifetime, not a character literal.
        } else when (c) {
            '"', '\'' -> quote = c
            '{' -> delta++
            '}' -> delta--
        }
        index++
    }
    return delta
}

private fun functionEnd(lines: List<String>, start: Int): Int {
    var parens = 0
    for (index in start until lines.size) {
        val line = lines[index]
        parens += line.count { it == '(' } - line.count { it == ')' }
        if (parens <= 0 && line.contains('{')) return blockEnd(lines, index, rust = true)
        if (parens <= 0 && line.trimEnd().endsWith(';')) return index + 1
    }
    return start + 1
}

private fun blockEnd(lines: List<String>, start: Int, rust: Boolean = false): Int {
    var depth = 0
    var seen = false
    for (index in start until lines.size) {
        val delta = braceDelta(lines[index], rust)
        if (lines[index].contains('{')) seen = true
        depth += delta
        if (seen && depth <= 0) return index + 1
    }
    return lines.size
}

private fun statementEnd(lines: List<String>, start: Int): Int {
    var depth = 0
    for (index in start until lines.size) {
        val line = lines[index]
        depth += line.count { it == '{' || it == '(' || it == '[' }
        depth -= line.count { it == '}' || it == ')' || it == ']' }
        val trimmed = line.trimEnd()
        if (depth <= 0 && (trimmed.endsWith(';') || trimmed.endsWith(',') || index == start && ';' in line)) return index + 1
    }
    return start + 1
}

private val IMPL = Regex("""^impl(?:\s*<[^>]*>)?\s+(?:[\w:]+(?:\s*<[^>]*>)?\s+for\s+)?([A-Za-z_][\w:]*)""")
private val TYPE = Regex("""^(?:pub(?:\([^)]*\))?\s+)?struct\s+([A-Za-z_]\w*)""")
private val ENUM = Regex("""^(?:pub(?:\([^)]*\))?\s+)?enum\s+([A-Za-z_]\w*)""")
private val FN = Regex("""^(?:pub(?:\([^)]*\))?\s+)?(?:default\s+)?(?:async\s+)?(?:unsafe\s+)?(?:extern\s+"[^"]+"\s+)?fn\s+([A-Za-z_]\w*)""")
private val CONST = Regex("""^(?:pub(?:\([^)]*\))?\s+)?(?:const|static)\s+(?:mut\s+)?([A-Za-z_]\w*)""")
private val ALIAS = Regex("""^(?:pub(?:\([^)]*\))?\s+)?type\s+([A-Za-z_]\w*)""")
private val MACRO = Regex("""^macro_rules!\s+([A-Za-z_]\w*)""")
private val FIELD = Regex("""^(?:pub(?:\([^)]*\))?\s+)?([A-Za-z_]\w*)\s*:""")
private val VARIANT = Regex("""^([A-Z][A-Za-z0-9_]*)\b""")
private val JS_CLASS = Regex("""^(?:export\s+)?(?:default\s+)?class\s+([A-Za-z_]\w*)""")
private val JS_METHOD = Regex("""^(?:static\s+)?(?:async\s+)?([A-Za-z_]\w*)\s*\([^)]*\)\s*\{""")
private val JS_FN = Regex("""^(?:export\s+)?(?:async\s+)?function\s+([A-Za-z_]\w*)|^(?:async\s+)?([A-Za-z_]\w*)\s*\([^)]*\)\s*\{""")
private val JS_HANDLER = Regex("""^[^=]*\.([A-Za-z_]\w*)\s*=\s*(?:async\s*)?(?:\([^)]*\)|[A-Za-z_$][\w$]*)\s*=>""")
private val JS_ASSIGN = Regex("""^(?:const|let|var)?\s*([A-Za-z_$][\w$]*)\s*=\s*(?:async\s*)?(?:\([^)]*\)|\{[^}]*\}|[A-Za-z_]\w*)\s*=>""")
private val INLINE_FIELD = Regex("""([A-Za-z_]\w*)\s*:(?!:)""")
private val JS_SKIP = setOf("if", "for", "while", "switch", "catch", "function", "return", "with")
private val PY_CLASS = Regex("""^class\s+([A-Za-z_]\w*)""")
private val PY_FN = Regex("""^(?:async\s+)?def\s+([A-Za-z_]\w*)""")
private val PY_CONST = Regex("""^([A-Z][A-Z0-9_]*)\s*=""")
private val SQL = Regex("""^CREATE\s+(?:VIRTUAL\s+TABLE|TABLE|VIEW|INDEX|UNIQUE\s+INDEX)(?:\s+IF\s+NOT\s+EXISTS)?\s+([A-Za-z_]\w*)""", RegexOption.IGNORE_CASE)
private val GENERIC = Regex(
    """(?:^|\s)(?:(?:public|private|protected|internal|pub|export|async|suspend|override|open|static|final)\s+){0,8}(?:(?:fun|function|def|fn|func)\s+([A-Za-z_][A-Za-z0-9_]*)|(?:class|interface|object|struct|enum|trait|record)\s+([A-Za-z_][A-Za-z0-9_]*))""",
)
