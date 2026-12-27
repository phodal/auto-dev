package cc.unitmesh.autodev.coding.tools

import cc.unitmesh.autodev.agent.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import kotlin.time.TimeSource

/** Programmatic callers such as scripts receive up to 1 MiB of structured output. */
internal const val STRUCTURED_OUTPUT_MAX_BYTES = 1024 * 1024
private const val HALF_OUTPUT = STRUCTURED_OUTPUT_MAX_BYTES / 2

/** Result shape for callers that read structuredContent, including non-zero exits. */
internal val bashOutputSchema = buildJsonObject {
    put("type", "object")
    put("required", JsonArray(listOf("output", "truncated", "exit_code", "wall_time_seconds").map(::JsonPrimitive)))
    put("properties", buildJsonObject {
        put("output", buildJsonObject {
            put("type", "string")
            put("description", "Combined stdout and stderr, possibly truncated")
        })
        put("truncated", buildJsonObject { put("type", "boolean") })
        put("full_output_path", buildJsonObject {
            put("type", "string")
            put("description", "Full output, when truncated")
        })
        put("full_output_error", buildJsonObject {
            put("type", "string")
            put("description", "Why the full output could not be saved, when truncated and saving failed")
        })
        put("exit_code", buildJsonObject { put("type", "number") })
        put("wall_time_seconds", buildJsonObject { put("type", "number") })
    })
}

/** Keep both ends for structured output, and count omitted bytes and lines for model-facing notices. */
private class CommandOutput {
    private var head = ""
    private val buffer = StringBuilder()
    private var totalBytes = 0L
    private var lineFeeds = 0
    private var bufferedBytes = 0
    private var lastLineBytes = 0

    fun append(chunk: String) {
        val size = chunk.utf8Size()
        totalBytes += size
        lineFeeds += chunk.count { it == '\n' }
        val newline = chunk.lastIndexOf('\n')
        lastLineBytes = if (newline < 0) lastLineBytes + size else chunk.substring(newline + 1).utf8Size()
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
        val text = snapshot(emptyText = "")
        return if (text.isEmpty()) status else "$text\n\n$status"
    }

    fun render(exitCode: Int? = null, seconds: Double = 0.0): ToolResult {
        val cut = truncation()
        val text = buildString {
            append(snapshot(cut, "(no output)"))
            if (exitCode != null && exitCode != 0) append("\n\nCommand exited with code $exitCode")
        }
        val details = buildJsonObject { if (cut.truncated) put("truncation", cut.toJson()) }
        val tail = buffer.toString()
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

    private fun truncation(): TruncationResult {
        val tail = buffer.toString()
        return truncateTail(tail).copy(
            totalBytes = totalBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            totalLines = lineFeeds + if (tail.isEmpty() || tail.endsWith('\n')) 0 else 1
        )
    }

    private fun snapshot(cut: TruncationResult = truncation(), emptyText: String): String = buildString {
        append(cut.content.ifEmpty { emptyText })
        if (!cut.truncated) return@buildString
        val start = cut.totalLines - cut.outputLines + 1
        if (cut.lastLinePartial) {
            append("\n\n[Showing last ${formatSize(cut.outputBytes)} of line $start (line is ${formatSize(lastLineBytes)}).]")
        } else {
            val cap = if (cut.truncatedBy == "bytes") " (${formatSize(cut.maxBytes)} limit)" else ""
            append("\n\n[Showing lines $start-${cut.totalLines} of ${cut.totalLines}$cap.]")
        }
    }
}

private fun timeoutStatus(message: String): String? = when {
    message.startsWith("timeout:") -> "Command timed out after ${message.substringAfter(':')} seconds"
    message.startsWith("Command timed out after ") -> message
    else -> null
}

fun createBashTool(process: ProcessOperations) = tool(
    "bash", BASH_DESCRIPTION, bashParameters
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
    val code = try {
        process.run(command, timeout, this, emit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        checkActive()
        val message = failure.message.orEmpty()
        val status = timeoutStatus(message) ?: if (message == "aborted") "Command aborted" else throw failure
        error(output.failure(status))
    }
    checkActive()
    checkNotNull(code) { output.failure("Command terminated without an exit code") }
    output.render(code, start.elapsedNow().inWholeMilliseconds / 1000.0)
}
