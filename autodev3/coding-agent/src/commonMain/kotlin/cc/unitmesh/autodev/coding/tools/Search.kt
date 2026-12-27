package cc.unitmesh.autodev.coding.tools

import cc.unitmesh.autodev.agent.ToolResult
import kotlinx.serialization.json.*

private fun JsonObject.path() = if ("path" in this) text("path") else "."
private fun JsonObject.limit(default: Int) = integer("limit", default).coerceIn(1, Int.MAX_VALUE - 1)

private fun results(
    lines: List<String>, empty: String, limit: Int, more: Boolean, kind: String, clipped: Boolean = false
): ToolResult {
    if (lines.isEmpty()) return textResult(empty)
    val cut = truncateHead(lines.joinToString("\n"), maxLines = Int.MAX_VALUE)
    val notices = mutableListOf<String>()
    val details = buildJsonObject {
        if (more) {
            val noun = when (kind) {
                "entry" -> "entries"
                "match" -> "matches"
                else -> "results"
            }
            val hint = if (kind == "entry") "" else ", or refine pattern"
            notices.add("$limit $noun limit reached. Use limit=${limit * 2L} for more$hint")
            put("${kind}LimitReached", limit)
        }
        if (cut.truncated) {
            notices.add("${formatSize(DEFAULT_MAX_BYTES)} limit reached")
            put("truncation", cut.toJson())
        }
        if (clipped) {
            notices.add("Some lines truncated to $GREP_MAX_LINE_LENGTH chars. Use read tool to see full lines")
            put("linesTruncated", true)
        }
    }
    val suffix = if (notices.isEmpty()) "" else notices.joinToString(". ", "\n\n[", "]")
    return textResult(cut.content + suffix, details)
}

fun createLsTool(search: SearchOperations) = tool(
    "ls", "List directory entries including dotfiles, sorted by name. Directories end in /. Default limit 500.",
    parameters("path" to stringField, "limit" to integerField)
) { args, _ ->
    val limit = args.limit(500)
    val entries = search.list(args.path(), this)
    checkActive()
    val lines = entries.sortedBy { it.name.lowercase() }.take(limit).map { if (it.isDirectory) it.name + "/" else it.name }
    results(lines, "(empty directory)", limit, entries.size > limit, "entry")
}

fun createFindTool(search: SearchOperations) = tool(
    "find", "Find files by glob pattern under path. Returns relative paths. Default limit 1000.",
    parameters("pattern" to stringField, "path" to stringField, "limit" to integerField, required = listOf("pattern"))
) { args, _ ->
    val limit = args.limit(1000)
    val matches = search.find(args.path(), args.text("pattern"), limit + 1, this)
    checkActive()
    results(matches.take(limit), "No files found matching pattern", limit, matches.size > limit, "result")
}

fun createGrepTool(search: SearchOperations) = tool(
    "grep", "Search files by regex or literal text. Optional file glob and surrounding context lines. Default limit 100.",
    parameters(
        "pattern" to stringField, "path" to stringField, "glob" to stringField, "limit" to integerField,
        "context" to integerField, "ignoreCase" to field("boolean"), "literal" to field("boolean"),
        required = listOf("pattern")
    )
) { args, _ ->
    val limit = args.limit(100)
    val query = GrepQuery(
        args.text("pattern"), args["glob"]?.jsonPrimitive?.content, args["ignoreCase"]?.jsonPrimitive?.boolean ?: false,
        args["literal"]?.jsonPrimitive?.boolean ?: false, args.integer("context", 0).coerceAtLeast(0)
    )
    val hits = search.grep(args.path(), query, limit + 1, this)
    checkActive()
    var matches = 0
    var clipped = false
    var last: GrepLine? = null
    val lines = mutableListOf<String>()
    for (hit in hits) {
        val match = hit.isMatch && matches < limit
        if (matches >= limit) {
            val anchor = checkNotNull(last)
            if (hit.path != anchor.path || hit.lineNumber - anchor.lineNumber > query.contextLines) continue
        }
        if (match) {
            matches++
            last = hit
        }
        val (text, shortened) = truncateLine(hit.text.trimEnd('\r', '\n'))
        if (shortened) clipped = true
        val sep = if (match) ":" else "-"
        lines.add("${hit.path}$sep${hit.lineNumber}$sep $text")
    }
    results(lines, "No matches found", limit, hits.count { it.isMatch } > limit, "match", clipped)
}
