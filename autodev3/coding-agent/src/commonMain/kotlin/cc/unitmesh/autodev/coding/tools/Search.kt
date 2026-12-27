package cc.unitmesh.autodev.coding.tools

import cc.unitmesh.autodev.agent.ToolResult
import kotlin.math.floor
import kotlinx.coroutines.yield
import kotlinx.serialization.json.*

/** Custom find hosts omit the "use a larger limit" hint that local fd-style search includes. */
internal interface FindLimitHints {
    val verboseFindLimit: Boolean
}

private val numberField = field("number")

private fun JsonObject.path() = if ("path" in this) text("path") else "."

private fun JsonObject.number(key: String): Double? = get(key)?.jsonPrimitive?.double

private fun JsonObject.limit(default: Int): Int {
    val raw = number("limit") ?: return default
    val floored = floor(raw)
    return when {
        floored < 1.0 -> 1
        floored >= (Int.MAX_VALUE - 1).toDouble() -> Int.MAX_VALUE - 1
        else -> floored.toInt()
    }
}

private fun JsonObject.contextLines(): Int {
    val raw = number("context") ?: return 0
    if (raw <= 0.0) return 0
    val floored = floor(raw)
    return if (floored >= Int.MAX_VALUE.toDouble()) Int.MAX_VALUE else floored.toInt()
}

private suspend fun OperationContext.pause() {
    // Return to the host so an abort right after execute() is visible before any lookup.
    yield()
    checkActive()
}

private fun results(
    lines: BoundedLines, empty: String, limit: Int, more: Boolean, kind: String,
    clipped: Boolean = false, verboseFindLimit: Boolean = true
): ToolResult {
    if (lines.totalLines == 0) return textResult(empty)
    val cut = lines.truncation()
    val notices = mutableListOf<String>()
    val details = buildJsonObject {
        if (more) {
            val noun = when (kind) {
                "entry" -> "entries"
                "match" -> "matches"
                else -> "results"
            }
            val notice = when {
                kind == "result" && !verboseFindLimit -> "$limit $noun limit reached"
                kind == "entry" -> "$limit $noun limit reached. Use limit=${limit * 2L} for more"
                else -> "$limit $noun limit reached. Use limit=${limit * 2L} for more, or refine pattern"
            }
            notices.add(notice)
            put("${kind}LimitReached", limit)
        }
        if (cut.truncated) {
            notices.add("${formatSize(DEFAULT_MAX_BYTES)} limit reached")
            // Pi exposes Number.MAX_SAFE_INTEGER for byte-only truncation.
            put("truncation", cut.toJson(reportedMaxLines = 9_007_199_254_740_991L))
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
    parameters("path" to stringField, "limit" to numberField)
) { args, _ ->
    pause()
    val limit = args.limit(500)
    val entries = search.list(args.path(), this)
    checkActive()
    val lines = entries.sortedBy { it.name.lowercase() }.take(limit).map { if (it.isDirectory) it.name + "/" else it.name }
    results(boundedLines(lines), "(empty directory)", limit, entries.size > limit, "entry")
}

fun createFindTool(search: SearchOperations) = tool(
    "find", "Find files by glob pattern under path. Returns relative paths. Default limit 1000.",
    parameters("pattern" to stringField, "path" to stringField, "limit" to numberField, required = listOf("pattern"))
) { args, _ ->
    pause()
    val limit = args.limit(1000)
    val output = BoundedLines()
    var seen = 0
    search.visitFind(args.path(), args.text("pattern"), limit + 1, this) { name ->
        checkActive()
        seen++
        if (seen <= limit) output.add(name)
        true
    }
    checkActive()
    val verbose = (search as? FindLimitHints)?.verboseFindLimit ?: true
    results(output, "No files found matching pattern", limit, seen > limit, "result", verboseFindLimit = verbose)
}

fun createGrepTool(search: SearchOperations) = tool(
    "grep", "Search files by regex or literal text. Optional file glob and surrounding context lines. Default limit 100.",
    parameters(
        "pattern" to stringField, "path" to stringField, "glob" to stringField, "limit" to numberField,
        "context" to numberField, "ignoreCase" to field("boolean"), "literal" to field("boolean"),
        required = listOf("pattern")
    )
) { args, _ ->
    pause()
    val limit = args.limit(100)
    val query = GrepQuery(
        args.text("pattern"), args["glob"]?.jsonPrimitive?.content, args["ignoreCase"]?.jsonPrimitive?.boolean ?: false,
        args["literal"]?.jsonPrimitive?.boolean ?: false, args.contextLines()
    )
    var matches = 0
    var seenMatches = 0
    var clipped = false
    var last: GrepLine? = null
    val lines = BoundedLines()
    search.visitGrep(args.path(), query, limit + 1, this) { hit ->
        checkActive()
        if (hit.isMatch) seenMatches++
        val match = hit.isMatch && matches < limit
        if (matches >= limit) {
            val anchor = checkNotNull(last)
            if (hit.path != anchor.path || hit.lineNumber - anchor.lineNumber > query.contextLines) return@visitGrep true
        }
        if (match) {
            matches++
            last = hit
        }
        val (text, shortened) = truncateLine(hit.text.trimEnd('\r', '\n'))
        if (shortened) clipped = true
        val sep = if (match) ":" else "-"
        lines.add("${hit.path}$sep${hit.lineNumber}$sep $text")
        true
    }
    checkActive()
    results(lines, "No matches found", limit, seenMatches > limit, "match", clipped)
}
