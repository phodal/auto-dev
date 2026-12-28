package cc.unitmesh.autodev.coding.tools

import kotlinx.serialization.json.*

/** Descriptions, examples and validation constraints are part of a model's token budget. */
data class ToolPromptContribution(val snippet: String, val guidelines: List<String> = emptyList())

val builtinContributions = mapOf(
    "read" to ToolPromptContribution("Read file contents", listOf("Use read to examine files instead of cat or sed.")),
    "edit" to ToolPromptContribution(
        "Make precise file edits with exact text replacement, including multiple disjoint edits in one call",
        listOf(
            "Use edit for targeted changes. Batch changes to one file in a single call.",
            "Each edits[].oldText must exactly and uniquely match the original file. Keep matches short and non-overlapping; " +
                "merge nearby changes without including large unchanged regions."
        )
    ),
    "write" to ToolPromptContribution("Create or overwrite files", listOf("Use write only for new files or complete rewrites.")),
    "bash" to ToolPromptContribution("Execute bash commands (ls, grep, find, etc.)"),
    "grep" to ToolPromptContribution("Search file contents for patterns (respects .gitignore)"),
    "find" to ToolPromptContribution("Find files by glob pattern (respects .gitignore)"),
    "ls" to ToolPromptContribution("List directory contents"),
    "codemode" to ToolPromptContribution(
        "Run a sandboxed script that calls the tools this session currently allows",
        listOf("Use codemode when several read-only lookups can be combined in one script.")
    )
)

internal const val READ_DESCRIPTION = "Read the contents of a file. Supports text files and images (jpg, png, gif, webp, bmp). " +
    "Images are sent as attachments. For text files, output is truncated to the first 2000 lines or " +
    "50KB, whichever is reached first. Use offset and limit to inspect a range. For a longer file, use the " +
    "next offset from the truncation notice until all required lines have been read."

internal fun readOutputSchema() = buildJsonObject {
    put("anyOf", JsonArray(listOf(
        buildJsonObject { put("type", "string") },
        buildJsonObject {
            put("type", "object")
            put("required", JsonArray(listOf("type", "data", "mimeType", "note").map { JsonPrimitive(it) }))
            put("properties", buildJsonObject {
                put("type", buildJsonObject { put("type", "string"); put("const", "image") })
                put("data", buildJsonObject { put("type", "string") })
                put("mimeType", buildJsonObject { put("type", "string") })
                put("note", buildJsonObject { put("type", "string") })
            })
        }
    )))
}

internal const val WRITE_DESCRIPTION = "Write text to a file. Creates the file and parent directories if missing. " +
    "If the file already exists the entire contents are replaced."

internal const val EDIT_DESCRIPTION = "Edit a single file using exact text replacement. Every edits[].oldText must " +
    "match a unique, non-overlapping region of the original file. If two changes affect the same block or nearby " +
    "lines, merge them into one edit instead of emitting overlapping edits. Do not include large unchanged regions " +
    "just to connect distant changes."

internal const val BASH_DESCRIPTION = "Execute a Bash command in the current working directory. Returns stdout and " +
    "stderr. Output is truncated to the last 2000 lines or 50KB, whichever is reached first. A non-zero exit code " +
    "indicates a failure. Optionally provide a timeout in seconds."

internal fun field(type: String, description: String) = buildJsonObject {
    put("type", type)
    put("description", description)
}

internal fun readParameters(number: String = "integer") = parameters(
    "path" to field("string", "Path to the file to read (relative or absolute)"),
    "offset" to field(number, "Line number to start reading from (1-indexed)"),
    "limit" to field(number, "Maximum number of lines to read"),
    required = listOf("path")
)

internal val writeParameters = parameters(
    "path" to field("string", "Path to the file to write (relative or absolute)"),
    "content" to field("string", "Content to write to the file"),
    required = listOf("path", "content")
)

internal val editParameters = parameters(
    "path" to field("string", "Path to the file to edit (relative or absolute)"),
    "edits" to buildJsonObject {
        put("type", "array")
        put("minItems", 1)
        put("description", "One or more targeted replacements. Each edit is matched against the original file, " +
            "not incrementally. Do not include overlapping or nested edits. If two changes touch the same block " +
            "or nearby lines, merge them into one edit instead.")
        put("items", parameters(
            "oldText" to field("string", "Exact text for one targeted replacement. It must be unique in the original " +
                "file and must not overlap with any other edits[].oldText in the same call."),
            "newText" to field("string", "Replacement text for this targeted edit."),
            required = listOf("oldText", "newText")
        ))
    },
    required = listOf("path", "edits")
)

internal val bashParameters = parameters(
    "command" to field("string", "Shell command to execute"),
    "timeout" to field("number", "Timeout in seconds (optional, no default timeout)"),
    required = listOf("command")
)
