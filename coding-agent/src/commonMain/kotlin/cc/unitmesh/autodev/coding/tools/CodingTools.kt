package cc.unitmesh.autodev.coding.tools

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.ToolDeclaration
import cc.unitmesh.autodev.ai.textBlock
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

/** Register only the capabilities the host supplies. Individual factories support narrower tool sets. */
fun codingTools(
    files: FileOperations? = null,
    process: ProcessOperations? = null,
    search: SearchOperations? = null
): List<AgentTool> = buildList {
    if (files != null) add(createReadTool(files))
    if (process != null) add(createBashTool(process))
    if (files != null) {
        add(createEditTool(files))
        add(createWriteTool(files))
    }
    if (search != null) {
        add(createLsTool(search))
        add(createFindTool(search))
        add(createGrepTool(search))
    }
}

internal fun field(type: String) = buildJsonObject { put("type", type) }
internal val stringField = field("string")
internal val integerField = field("integer")

internal fun parameters(vararg props: Pair<String, JsonObject>, required: List<String> = emptyList()) =
    buildJsonObject {
        put("type", "object")
        put("properties", JsonObject(mapOf(*props)))
        put("required", JsonArray(required.map { JsonPrimitive(it) }))
        put("additionalProperties", false)
    }

internal fun tool(
    name: String,
    description: String,
    schema: JsonObject,
    mode: ExecutionMode = ExecutionMode.PARALLEL,
    prepare: (JsonObject) -> JsonObject = { it },
    execute: suspend OperationContext.(JsonObject, ToolUpdate) -> ToolResult
) = AgentTool(ToolDeclaration(name, description, schema), mode, { raw ->
    prepare(raw as? JsonObject ?: error("Expected object arguments for $name"))
}) { id, args, signal, update ->
    val context = OperationContext(id, signal)
    context.checkActive()
    try {
        val result = context.execute(args, update)
        context.checkActive()
        result
    } catch (e: CancellationException) {
        // A signal abort is a tool failure. Coroutine cancellation must still propagate to the parent.
        context.checkActive()
        throw e
    }
}

internal fun JsonObject.text(key: String): String =
    requireNotNull((get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content) { "Expected string '$key'" }

internal fun JsonObject.integer(key: String, default: Int): Int {
    val value = get(key)?.jsonPrimitive?.double ?: return default
    require(value == value.toInt().toDouble()) { "Expected integer '$key'" }
    return value.toInt()
}

internal fun textResult(
    text: String, details: JsonObject = JsonObject(emptyMap()), structured: JsonElement? = null, error: Boolean = false
) = ToolResult(buildJsonObject {
    put("content", JsonArray(listOf(textBlock(text))))
    if (details.isNotEmpty()) put("details", details)
    if (structured != null) put("structuredContent", structured)
    if (error) put("isError", true)
})

private fun readImageResult(shown: String, mimeType: String, processed: ProcessedReadImage) = ToolResult(buildJsonObject {
    val note = readImageNote(shown, mimeType, processed)
    val content = buildJsonArray {
        add(textBlock(note))
        if (processed.ok) add(imageBlock(processed.data, processed.mimeType))
    }
    put("content", content)
    put("structuredContent", if (processed.ok) imageStructured(processed.data, processed.mimeType, note) else JsonPrimitive(note))
})

fun createReadTool(files: FileOperations, imageCodec: ImagePixelCodec? = null) = tool(
    "read", READ_DESCRIPTION, readParameters()
) { args, _ ->
    val path = args.text("path")
    val offset = args.integer("offset", 1).coerceAtLeast(1)
    val limit = args.integer("limit", Int.MAX_VALUE)
    require(limit >= 0) { "limit must be non-negative" }
    val bytes = files.readBytes(path, this)
    checkActive()
    val mime = detectSupportedImageMimeType(sniffBytes(bytes))
    if (mime != null) return@tool readImageResult(path, mime, processReadImage(bytes, mime, codec = imageCodec))
    require(0.toByte() !in bytes) { "Unsupported binary file" }
    val raw = bytes.decodeToString(throwOnInvalidSequence = true)
    val starts = lineStarts(raw)
    val total = starts.lastIndex + if (raw.isEmpty() || raw.endsWith('\n')) 1 else 0
    require(offset <= total) { "Offset $offset is beyond end of file ($total lines total)" }
    val end = offset - 1 + minOf(limit, total - offset + 1)
    val selected = when {
        limit == 0 -> ""
        end == total -> raw.substring(starts[offset - 1])
        else -> raw.substring(starts[offset - 1], starts[end] - 1)
    }
    val cut = truncateHead(selected)
    val size = formatSize(DEFAULT_MAX_BYTES)
    val output = when {
        cut.firstLineExceedsLimit -> {
            val lineSize = formatSize(selected.substringBefore('\n').utf8Size())
            "[Line $offset is $lineSize, exceeds $size limit. Use a byte-range reader to inspect this line.]"
        }
        cut.truncated -> {
            val next = offset + cut.outputLines
            val note = if (cut.truncatedBy == "bytes") " ($size limit)" else ""
            "${cut.content}\n\n[Showing lines $offset-${next - 1} of $total$note. Use offset=$next to continue.]"
        }
        end < total -> "$selected\n\n[${total - end} more lines in file. Use offset=${end + 1} to continue.]"
        else -> selected
    }
    val details = buildJsonObject { if (cut.truncated) put("truncation", cut.toJson()) }
    textResult(output, details, JsonPrimitive(output))
}

fun createWriteTool(files: FileOperations) = tool(
    "write", WRITE_DESCRIPTION, writeParameters,
    ExecutionMode.SEQUENTIAL
) { args, _ ->
    val path = args.text("path")
    files.write(path, args.text("content"), null, this)
    textResult("Successfully wrote to $path")
}

private fun JsonObject.isEdit() =
    (this["oldText"] as? JsonPrimitive)?.isString == true && (this["newText"] as? JsonPrimitive)?.isString == true

fun prepareEditArguments(args: JsonObject): JsonObject {
    val raw = args["edits"]
    val value = if (raw is JsonPrimitive && raw.isString) {
        try { Json.parseToJsonElement(raw.content) } catch (_: IllegalArgumentException) { raw }
    } else raw
    val edits = when {
        value is JsonArray -> value
        value is JsonObject && value.isEdit() -> JsonArray(listOf(value))
        raw == null -> JsonArray(emptyList())
        else -> return args
    }
    if (args.isEdit()) {
        val legacy = buildJsonObject {
            put("oldText", args.getValue("oldText"))
            put("newText", args.getValue("newText"))
        }
        return JsonObject((args - "oldText" - "newText") + ("edits" to JsonArray(edits + legacy)))
    }
    return if (edits === raw || raw == null) args else JsonObject(args + ("edits" to edits))
}

fun createEditTool(files: FileOperations, nfkc: (String) -> String = { it }) = tool(
    "edit", EDIT_DESCRIPTION, editParameters,
    ExecutionMode.SEQUENTIAL, ::prepareEditArguments
) { args, _ ->
    val path = args.text("path")
    val edits = args["edits"]?.jsonArray.orEmpty().map {
        Edit(it.jsonObject.text("oldText"), it.jsonObject.text("newText"))
    }
    require(edits.isNotEmpty()) { "Edit tool input is invalid. edits must contain at least one replacement." }
    val raw = files.read(path, this)
    checkActive()
    val (bom, original) = splitBom(raw)
    val (base, changed, replacements) = applyEditsToNormalizedContent(normalizeToLF(original), edits, path, nfkc)
    checkActive()
    val diff = generateEditDiff(path, base, changed, replacements)
    val content = if (original == base) changed else applyReplacementsToOriginal(original, replacements)
    val details = buildJsonObject {
        put("diff", diff.diff)
        put("patch", diff.patch)
        diff.firstChangedLine?.let { put("firstChangedLine", it) }
    }
    checkActive()
    files.write(path, bom + content, raw, this)
    textResult("Successfully replaced ${edits.size} block(s) in $path.", details)
}
