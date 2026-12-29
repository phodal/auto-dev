package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.coding.tools.ProcessOperations
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction.REPLACE
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

/** Opt-in trusted local bash. The working directory is not a sandbox. */
class JvmProcessOperations(root: Path) : ProcessOperations {
    private val directory = root.toRealPath().toFile().also { require(it.isDirectory) }

    override suspend fun run(
        command: String,
        timeoutSeconds: Double?,
        context: OperationContext,
        emit: suspend (String) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        context.checkActive()
        if (!Files.isExecutable(Path.of("/bin/bash"))) {
            throw UnsupportedOperationException("Local shell requires /bin/bash")
        }
        // Keep ordinary background jobs attached to the shell until they finish.
        val builder = ProcessBuilder("/bin/bash", "--noprofile", "--norc", "-c", "trap 'wait' EXIT\n$command")
            .directory(directory).redirectErrorStream(true)

        suspend fun execute(): Int = coroutineScope {
            // Also interrupt a suspended consumer. External abort predicates need polling.
            val monitor = launch {
                while (true) {
                    delay(25)
                    context.checkActive()
                }
            }
            try {
                checkNotNull(builder.runLocal(context) { emit(it); true })
            } finally {
                monitor.cancel()
            }
        }

        if (timeoutSeconds == null) return@withContext execute()
        require(timeoutSeconds.isFinite() && timeoutSeconds > 0) { "Invalid timeout" }
        withTimeoutOrNull(ceil(timeoutSeconds * 1000).toLong()) { execute() }
            ?: error("Command timed out after $timeoutSeconds seconds")
    }
}

internal fun ProcessBuilder.retainProcessEnvironment() {
    environment().keys.retainAll(setOf("PATH", "LANG", "LC_ALL", "LC_CTYPE", "TMPDIR", "TZ"))
}

/** Returns null when the consumer has enough output and requests an early stop. */
internal suspend fun ProcessBuilder.runLocal(
    context: OperationContext,
    consume: suspend (String) -> Boolean
): Int? {
    retainProcessEnvironment()
    context.checkActive()
    val process = start()
    try {
        process.outputStream.close()
        val stderr = ByteArrayOutputStream()
        val errors = ByteArray(4096)
        val bytes = ByteBuffer.allocate(8192)
        val chars = CharBuffer.allocate(bytes.capacity())
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(REPLACE).onUnmappableCharacter(REPLACE)
        // A blocking pipe read can outlive the shell if a detached job inherited the pipe.
        // Only read available bytes and retain incomplete UTF-8 sequences across reads.
        while (true) {
            context.checkActive()
            val exited = !process.isAlive
            val err = process.errorStream
            val pending = minOf(err.available(), errors.size)
            if (pending > 0) {
                val n = err.read(errors, 0, pending)
                if (n > 0) stderr.write(errors, 0, minOf(n, errors.size - stderr.size()))
            }
            val input = process.inputStream
            val count = minOf(input.available(), bytes.remaining())
            val done = exited && count == 0 && pending == 0
            if (count > 0) {
                val n = input.read(bytes.array(), bytes.position(), count)
                if (n > 0) bytes.position(bytes.position() + n)
            } else if (!done) {
                if (pending == 0) delay(10)
                continue
            }
            decoder.decode(bytes.flip(), chars, done)
            bytes.compact()
            if (chars.position() > 0 && !consume(chars.flip().toString())) return null
            chars.clear()
            if (done) break
        }
        context.checkActive()
        val code = process.exitValue()
        if (!redirectErrorStream() && code !in 0..1) {
            error("${command().first()} exited with code $code: ${stderr.toString(Charsets.UTF_8).trim()}")
        }
        return code
    } finally {
        try {
            if (process.isAlive) process.stopTree()
        } finally {
            process.inputStream.close()
            process.errorStream.close()
        }
    }
}

internal fun Process.stopTree() {
    // Snapshot before killing the parent, otherwise its children can be reparented.
    try {
        descendants().use { children ->
            children.toList().asReversed().forEach { it.destroyForcibly() }
        }
    } finally {
        destroyForcibly()
        waitFor(1, TimeUnit.SECONDS)
    }
}
