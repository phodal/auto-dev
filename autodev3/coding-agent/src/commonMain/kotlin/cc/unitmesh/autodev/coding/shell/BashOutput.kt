package cc.unitmesh.autodev.coding.shell

import cc.unitmesh.autodev.coding.tools.DEFAULT_MAX_BYTES
import cc.unitmesh.autodev.coding.tools.sliceTail
import cc.unitmesh.autodev.coding.tools.truncateTail
import cc.unitmesh.autodev.coding.tools.utf8Size

internal class BashOutput(
    private val openLog: (() -> BashLog)?,
    private val onChunk: (String) -> Unit
) {
    private val ansi = BashAnsi()
    private val chunks = ArrayDeque<String>()
    private var received = 0L
    private var retained = 0
    private var dropped = false
    private var accepting = true
    private var log: BashLog? = null
    private var logError: String? = null

    fun append(raw: String) {
        if (!accepting) return
        received += raw.utf8Size()
        accept(ansi.decode(raw))
    }

    private fun accept(text: String) {
        if (text.isEmpty()) return
        if (received > DEFAULT_MAX_BYTES) ensureLog()
        log?.let { file -> save { file.write(text) } }

        // Evict whole deltas like Pi, but bound even a single oversized write.
        val capacity = DEFAULT_MAX_BYTES * 2
        val chunk = sliceTail(text, capacity)
        if (chunk.length < text.length) dropped = true
        chunks.addLast(chunk)
        retained += chunk.length
        while (retained > capacity) {
            retained -= chunks.removeFirst().length
            dropped = true
        }
        onChunk(text)
    }

    fun finish(exitCode: Int?, cancelled: Boolean): BashResult {
        accepting = false
        accept(ansi.decode("", flush = true))
        val tail = truncateTail(chunks.joinToString(""))
        val truncated = dropped || tail.truncated
        if (truncated) ensureLog()
        var path: String? = null
        log?.let { file ->
            log = null
            save { path = file.close(true) }
        }
        return BashResult(tail.content, exitCode.takeUnless { cancelled }, cancelled, truncated,
            path, logError.takeIf { truncated })
    }

    private fun ensureLog() {
        if (log != null || logError != null || openLog == null) return
        save {
            val file = openLog()
            log = file
            for (chunk in chunks) file.write(chunk)
        }
    }

    private inline fun save(action: () -> Unit) {
        try {
            action()
        } catch (failure: Exception) {
            logError = failure.message ?: failure.toString()
            discardLog()
        }
    }

    private fun discardLog() {
        val file = log ?: return
        log = null
        // Discard is best-effort. Preserve the original failure if closing also fails.
        val _ = runCatching { file.close(false) }
    }

    fun discard() {
        accepting = false
        discardLog()
    }
}
