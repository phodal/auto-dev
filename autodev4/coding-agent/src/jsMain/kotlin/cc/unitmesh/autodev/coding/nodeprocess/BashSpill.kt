package cc.unitmesh.autodev.coding.nodeprocess

import cc.unitmesh.autodev.coding.shell.BashLog
import cc.unitmesh.autodev.coding.tools.DEFAULT_MAX_BYTES
import cc.unitmesh.autodev.coding.tools.DEFAULT_MAX_LINES
import cc.unitmesh.autodev.coding.tools.ProcessOperations
import kotlinx.coroutines.CancellationException

/** Stream truncated bash output to a private log without retaining the full text in memory. */
internal class BashSpill(private val host: dynamic) {
    private val pending = mutableListOf<String>()
    private var bytes = 0L
    private var newlines = 0
    private var openLine = false
    private var log: BashLog? = null
    private var live = true
    var path: String? = null
        private set
    var error: String? = null
        private set

    fun wrap(inner: ProcessOperations) = ProcessOperations { command, timeout, context, emit ->
        try {
            inner.run(command, timeout, context) { chunk ->
                append(chunk)
                emit(chunk)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cause: dynamic) {
            if (cause is CancellationException) throw cause
            if (cause is Exception) throw cause
            throw IllegalStateException(cause?.message as? String ?: cause.toString())
        }
    }

    fun append(chunk: String) {
        if (!live || chunk.isEmpty() || error != null) return
        bytes += chunk.encodeToByteArray().size
        for (ch in chunk) {
            if (ch == '\n') {
                newlines++
                openLine = false
            } else openLine = true
        }
        if (log == null && overflow()) open()
        if (error != null) return
        val file = log
        if (file != null) save { file.write(chunk) } else pending.add(chunk)
    }

    fun annotate(result: dynamic) {
        if (result?.details?.truncation?.truncated != true) return
        if (result.details == null) result.details = js("({})")
        if (path != null) result.details.fullOutputPath = path
        else if (error != null) result.details.fullOutputError = error
        val content = result.content
        if (content != null && content.length > 0 && content[0]?.type == "text") {
            content[0].text = notice(content[0].text as String)
        }
    }

    fun attach(result: dynamic) {
        val modelCut = result?.details?.truncation?.truncated == true
        val structuredCut = result?.structuredContent?.truncated == true
        if (!modelCut && !structuredCut) {
            discard()
            return
        }
        keep()
        annotate(result)
        val structured = result.structuredContent
        if (structuredCut && structured != null) {
            if (path != null) structured.full_output_path = path
            else if (error != null) structured.full_output_error = error
        }
    }

    fun retainFailure(message: String): String {
        if (!overflow() && log == null && path == null) {
            discard()
            return message
        }
        keep()
        return notice(message)
    }

    fun discard() {
        live = false
        pending.clear()
        finish(false)
        path = null
    }

    private fun overflow() = bytes > DEFAULT_MAX_BYTES || newlines + (if (openLine) 1 else 0) > DEFAULT_MAX_LINES

    private fun keep() {
        live = false
        if (log == null && error == null) open()
        finish(true)
    }

    private fun open() {
        save {
            val created = NodeOutputLog(host)
            log = created
            path = created.file
            for (chunk in pending) created.write(chunk)
            pending.clear()
        }
    }

    private fun finish(keep: Boolean) {
        val file = log ?: return
        log = null
        save { path = file.close(keep) }
        if (!keep) path = null
    }

    private inline fun save(action: () -> Unit) {
        try {
            action()
        } catch (cause: dynamic) {
            error = cause?.message as? String ?: cause.toString()
            val file = log
            log = null
            path = null
            pending.clear()
            if (file != null) try {
                file.close(false)
            } catch (_: dynamic) {
            }
        }
    }

    private fun notice(text: String): String {
        val note = when {
            path != null -> "Full output: $path"
            error != null -> "Could not save the full output: $error"
            else -> return text
        }
        val start = text.lastIndexOf("[Showing ")
        if (start < 0) return text
        val end = text.indexOf(']', start)
        if (end < 0) return text
        return text.substring(0, end).removeSuffix(".") + ". $note]" + text.substring(end + 1)
    }
}

/** Same exclusive 0600 log as the session bash adapter, without a guessable name. */
private class NodeOutputLog(host: dynamic) : BashLog {
    private val fs: dynamic = host.fs
    val file: String
    private val fd: dynamic

    init {
        val env = host.process?.env
        val dir = (env?.TMPDIR as? String) ?: (env?.TEMP as? String) ?: (env?.TMP as? String)
        val root = if (dir.isNullOrEmpty()) "/tmp" else dir
        val id = js("globalThis.crypto.randomUUID()") as String
        file = host.path.join(root, "autodev3-bash-$id.log")
        fd = fs.openSync(file, "wx", 0x180)
    }

    override fun write(text: String) {
        fs.writeFileSync(fd, text, "utf8")
    }

    override fun close(keep: Boolean): String? {
        try {
            fs.closeSync(fd)
        } catch (cause: dynamic) {
            try {
                fs.unlinkSync(file)
            } catch (_: dynamic) {
            }
            throw cause
        }
        if (keep) return file
        try {
            fs.unlinkSync(file)
        } catch (_: dynamic) {
        }
        return null
    }
}
