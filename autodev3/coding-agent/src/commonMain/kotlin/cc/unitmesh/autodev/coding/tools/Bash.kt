package cc.unitmesh.autodev.coding.tools

import cc.unitmesh.autodev.agent.ToolResult
import kotlinx.serialization.json.*
import kotlin.time.TimeSource

private const val HALF_OUTPUT = 512 * 1024

/** Keep both ends for structured output, and count omitted bytes and lines for model-facing notices. */
private class CommandOutput {
    private var head = ""
    private val buffer = StringBuilder()
    private var totalBytes = 0L
    private var lineFeeds = 0
    private var bufferedBytes = 0

    fun append(chunk: String) {
        val size = chunk.utf8Size()
        totalBytes += size
        lineFeeds += chunk.count { it == '\n' }
        buffer.append(chunk)
        bufferedBytes += size
        // Compact in batches so a chatty process does not recopy the tail on every write.
        if (bufferedBytes > 2 * HALF_OUTPUT) {
            val bytes = buffer.toString().encodeToByteArray()
            if (head.isEmpty()) head = bytes.decodeToString(0, bytes.boundary(HALF_OUTPUT, -1))
            val start = bytes.boundary(bytes.size - HALF_OUTPUT, 1)
            buffer.clear().append(bytes.decodeToString(start))
            bufferedBytes = bytes.size - start
        }
    }

    fun failure(status: String): String {
        val partial = truncateTail(buffer.toString()).content
        return if (partial.isEmpty()) status else "$partial\n\n$status"
    }

    fun render(exitCode: Int? = null, seconds: Double = 0.0): ToolResult {
        val tail = buffer.toString()
        val cut = truncateTail(tail).copy(
            totalBytes = totalBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            totalLines = lineFeeds + if (tail.isEmpty() || tail.endsWith('\n')) 0 else 1
        )
        val text = buildString {
            append(cut.content.ifEmpty { "(no output)" })
            if (cut.truncated) {
                val start = cut.totalLines - cut.outputLines + 1
                if (cut.lastLinePartial) {
                    append("\n\n[Showing last ${formatSize(cut.outputBytes)} starting at line $start.]")
                } else {
                    val cap = if (cut.truncatedBy == "bytes") " (${formatSize(cut.maxBytes)} limit)" else ""
                    append("\n\n[Showing lines $start-${cut.totalLines} of ${cut.totalLines}$cap.]")
                }
            }
            if (exitCode != null && exitCode != 0) append("\n\nCommand exited with code $exitCode")
        }
        val details = buildJsonObject { if (cut.truncated) put("truncation", cut.toJson()) }
        val structured = if (exitCode == null) null else buildJsonObject {
            val output = if (head.isEmpty()) tail else {
                val bytes = tail.encodeToByteArray()
                val start = bytes.boundary(bytes.size - HALF_OUTPUT, 1)
                val omitted = totalBytes - head.utf8Size() - (bytes.size - start)
                "$head\n\n[... $omitted bytes omitted ...]\n\n" + bytes.decodeToString(start)
            }
            put("output", output)
            put("truncated", head.isNotEmpty())
            put("exit_code", exitCode)
            put("wall_time_seconds", seconds)
        }
        return textResult(text, details, structured, error = exitCode != null && exitCode != 0)
    }
}

fun createBashTool(process: ProcessOperations) = tool(
    "bash", "Run a command in the workspace, with optional timeout in seconds. Shows the last 2000 lines or 50KB.",
    parameters("command" to stringField, "timeout" to field("number"), required = listOf("command"))
) { args, update ->
    val timeout = args["timeout"]?.jsonPrimitive?.double
    if (timeout != null) {
        require(timeout.isFinite() && timeout > 0) { "Invalid timeout: must be a finite number of seconds" }
        require(timeout <= Int.MAX_VALUE / 1000.0) { "Invalid timeout: maximum is 2147483.647 seconds" }
    }
    val output = CommandOutput()
    val start = TimeSource.Monotonic.markNow()
    var lastUpdate = -100L
    val command = args.text("command")
    val emit: suspend (String) -> Unit = { chunk ->
        checkActive()
        output.append(chunk)
        val now = start.elapsedNow().inWholeMilliseconds
        if (now - lastUpdate >= 100) {
            update(output.render())
            checkActive()
            lastUpdate = now
        }
    }
    val code = process.run(command, timeout, this, emit)
    checkActive()
    checkNotNull(code) { output.failure("Command terminated without an exit code") }
    output.render(code, start.elapsedNow().inWholeMilliseconds / 1000.0)
}
