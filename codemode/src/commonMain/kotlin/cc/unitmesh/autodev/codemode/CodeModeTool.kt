package cc.unitmesh.autodev.codemode

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.ExecutionMode
import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.ToolDeclaration
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.coding.tools.DEFAULT_MAX_BYTES
import cc.unitmesh.autodev.coding.tools.DEFAULT_MAX_LINES
import cc.unitmesh.autodev.coding.tools.truncateHead
import kotlinx.serialization.json.*

const val CODEMODE_DESCRIPTION =
    "Run a sandboxed guest script that can call the tools this session currently allows. " +
        "Phase 1 accepts JavaScript only. Inside the script use await tools.<name>(args), " +
        "text() or return to produce output, and api/searchTools/describeTool/describeNamespace " +
        "to discover tools. The guest has no filesystem or network access."

fun createCodemodeTool(
    broker: CodeModeBroker,
    engines: CodeModeEngines,
    language: GuestLanguage = GuestLanguage.JAVASCRIPT,
    limits: CodeModeLimits = CodeModeLimits()
) = AgentTool(
    ToolDeclaration(CODEMODE_TOOL, CODEMODE_DESCRIPTION, codeModeParameters()),
    ExecutionMode.SEQUENTIAL
) { id, args, signal, _ ->
    val source = args.string("code") ?: error("code is required")
    val timeout = args["timeout_ms"]?.jsonPrimitive?.longOrNull?.coerceIn(1, limits.timeoutMs) ?: limits.timeoutMs
    val engine = engines.engine(language)
    check(engine.language == language) { "Engine language ${engine.language} does not match $language" }
    val result = engine.execute(
        CodeModeRequest(language, source, broker.allowedTools(), limits.copy(timeoutMs = timeout)),
        broker.guestHost(id, signal),
        signal
    )
    val text = formatCodeModeResult(result)
    val cut = truncateHead(text, DEFAULT_MAX_LINES, DEFAULT_MAX_BYTES)
    val shown = if (cut.firstLineExceedsLimit && cut.content.isEmpty()) {
        utf8Prefix(text.substringBefore('\n'), DEFAULT_MAX_BYTES)
    } else cut.content
    val truncated = result.truncated || cut.truncated
    val truncatedBy = cut.truncatedBy ?: result.truncatedBy
    val details = buildJsonObject {
        put("ok", result.ok)
        put("language", language.name.lowercase())
        result.pid?.let { put("pid", it) }
        if (truncated) {
            put("truncation", truncationDetails(cut, shown, truncatedBy))
        }
        result.error?.let { error ->
            put("errorKind", error.kind)
        }
    }
    ToolResult(buildJsonObject {
        put("content", JsonArray(listOf(textBlock(if (truncated) {
            shown + "\n\n[Output truncated to ${cut.maxLines} lines or ${cut.maxBytes} bytes.]"
        } else shown))))
        put("details", details)
        if (!result.ok) put("isError", true)
    })
}

internal fun formatCodeModeResult(result: CodeModeResult): String {
    val parts = mutableListOf<String>()
    parts.addAll(result.output)
    if (result.ok && result.value != null && result.value != JsonNull) {
        parts.add(if (result.value is JsonPrimitive && result.value.isString) result.value.content else result.value.toString())
    }
    if (!result.ok) {
        val error = result.error
        val message = error?.message?.takeIf { it.isNotBlank() }
        val stack = error?.stack?.takeIf { it.isNotBlank() }
        when {
            message != null && stack != null && !stack.contains(message) -> {
                parts.add(message)
                parts.add(stack)
            }
            stack != null -> parts.add(stack)
            message != null -> parts.add(message)
            else -> parts.add("Code Mode execution failed")
        }
    }
    return parts.joinToString("\n").ifBlank { if (result.ok) "" else "Code Mode execution failed" }
}

private fun codeModeParameters() = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        putJsonObject("code") {
            put("type", "string")
            put("description", "Guest script body. Top-level await and return are supported.")
        }
        putJsonObject("timeout_ms") {
            put("type", "integer")
            put("description", "Optional deadline in milliseconds, capped by the host.")
        }
    }
    put("required", JsonArray(listOf(JsonPrimitive("code"))))
    put("additionalProperties", false)
}

internal fun utf8Prefix(text: String, maxBytes: Int): String {
    if (maxBytes <= 0) return ""
    var used = 0
    var end = 0
    var index = 0
    while (index < text.length) {
        val width = if (text[index].isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()) 2 else 1
        val next = text.substring(index, index + width)
        val size = next.encodeToByteArray().size
        if (used + size > maxBytes) break
        used += size
        index += width
        end = index
    }
    return text.substring(0, end)
}

private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull

// TruncationResult.toJson is internal; rebuild the same fields the coding tools already record.
private fun truncationDetails(
    cut: cc.unitmesh.autodev.coding.tools.TruncationResult,
    shown: String,
    truncatedBy: String?
) = buildJsonObject {
    val outputLines = if (shown.isEmpty()) 0 else shown.count { it == '\n' } + if (shown.endsWith('\n')) 0 else 1
    put("content", shown)
    put("truncated", true)
    truncatedBy?.let { put("truncatedBy", JsonPrimitive(it)) }
    put("totalLines", cut.totalLines)
    put("totalBytes", cut.totalBytes)
    put("outputLines", outputLines)
    put("outputBytes", shown.encodeToByteArray().size)
    put("lastLinePartial", cut.lastLinePartial || shown != cut.content)
    put("firstLineExceedsLimit", cut.firstLineExceedsLimit)
    put("maxLines", cut.maxLines)
    put("maxBytes", cut.maxBytes)
}
