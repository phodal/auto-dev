package cc.unitmesh.autodev.host.jvm

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Base64

/**
 * Counts for one check invocation. Zero checks is legal and proves nothing:
 * an empty run must never be read as a passing run.
 */
@Serializable
data class CheckCounts(
    val discovered: Int,
    val executed: Int,
    val passed: Int,
    val failed: Int,
    val skipped: Int,
) {
    init {
        require(listOf(discovered, executed, passed, failed, skipped).all { it >= 0 }) {
            "Check counts must not be negative"
        }
        // Compare in Long so no sum can wrap around.
        require(executed.toLong() <= discovered.toLong()) { "Executed checks exceed discovered checks" }
        require(passed.toLong() + failed.toLong() <= executed.toLong()) {
            "Passed and failed checks exceed executed checks"
        }
        require(executed.toLong() + skipped.toLong() <= discovered.toLong()) {
            "Executed and skipped checks exceed discovered checks"
        }
    }

    /** True only when at least one check executed and none failed. Never inferred from zero tests. */
    internal val allPassed: Boolean get() = discovered > 0 && passed == discovered
}

@Serializable
data class CheckInvocation(
    val sessionId: String,
    val taskId: String,
    val attemptId: String,
    val callId: String,
    val workspace: String,
    val target: String,
    val backend: String,
    val source: String,
    val artifact: ArtifactVersion,
    val runner: String,
    val command: List<String>,
    val startedAtMillis: Long,
    val ordinal: Long,
) {
    init {
        val identity = listOf(sessionId, taskId, attemptId, callId, workspace, target, backend, source, runner)
        require(identity.all { it.isNotBlank() }) { "Check invocation identity fields must not be blank" }
        require(command.isNotEmpty()) { "Check invocation command must not be empty" }
        require(startedAtMillis >= 0L) { "startedAtMillis must not be negative" }
        require(ordinal > 0L) { "ordinal must be positive" }
    }
}

/** Raw result of a check run. It records exit code and counts only; it never carries an acceptance verdict. */
@Serializable
data class CheckResult(
    val exitCode: Int,
    val counts: CheckCounts?,
    val output: String,
    val truncated: Boolean,
)

@Serializable
data class CheckReport(
    val invocation: CheckInvocation,
    val endedAtMillis: Long,
    val result: CheckResult,
) {
    init {
        require(endedAtMillis >= invocation.startedAtMillis) { "Check report ended before it started" }
    }
}

@Serializable
data class ReportRef(
    val file: String,
    val sha256: String,
    val bytes: Long,
)

/** Evidence pointer for one check invocation. It carries no `passed` flag and no business acceptance. */
@Serializable
data class ExecutionEvidence(
    val invocation: CheckInvocation,
    val endedAtMillis: Long,
    val exitCode: Int,
    val counts: CheckCounts?,
    val truncated: Boolean,
    val report: ReportRef,
)

/**
 * Report files kept in a dedicated host directory outside the workspace.
 *
 * File names are a safe, unambiguous digest of session/task/attempt/call, so an evidence
 * pointer read back from durable storage can only ever resolve to its expected path.
 * Every write is CREATE_NEW: one invocation owns exactly one report.
 */
class CheckReports(directory: Path) {
    private val root: Path = directory.toAbsolutePath().normalize()

    internal fun requireOutside(workspace: Path) {
        var parent = root
        while (Files.notExists(parent, LinkOption.NOFOLLOW_LINKS)) parent = requireNotNull(parent.parent)
        require(!parent.toRealPath().resolve(parent.relativize(root)).startsWith(workspace.toRealPath())) {
            "Check reports must be outside the workspace"
        }
    }

    internal fun write(report: CheckReport): ExecutionEvidence {
        val name = fileNameFor(report.invocation)
        val target = expectedPath(name)
        val bytes = JSON.encodeToString(report).toByteArray(Charsets.UTF_8)
        check(bytes.size.toLong() <= MAX_REPORT_BYTES) { "Check report exceeds $MAX_REPORT_BYTES bytes" }
        Files.createDirectories(root)
        requireDirectory()

        var created = false
        try {
            // CREATE_NEW refuses an existing report and a symlink at the target path.
            FileChannel.open(
                target,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS,
            ).use { channel ->
                created = true
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            val readBack = readOwned(expectedPath(name), MAX_REPORT_BYTES, bytes.size.toLong(), sha256(bytes))
            check(readBack != null) { "Check report could not be read back after writing" }
        } catch (failure: Throwable) {
            // A partial or unreadable write must not leave a report that looks valid.
            if (created) try { Files.deleteIfExists(target) } catch (e: java.io.IOException) { failure.addSuppressed(e) }
            throw failure
        }

        return ExecutionEvidence(
            invocation = report.invocation,
            endedAtMillis = report.endedAtMillis,
            exitCode = report.result.exitCode,
            counts = report.result.counts,
            truncated = report.result.truncated,
            report = ReportRef(name, sha256(bytes), bytes.size.toLong()),
        )
    }

    /**
     * Re-reads only the expected path for [evidence], without following symlinks and with a
     * bounded read. Missing, corrupt, oversized, foreign or swapped reports return false.
     */
    fun valid(evidence: ExecutionEvidence): Boolean {
        val name = runCatching { fileNameFor(evidence.invocation) }.getOrNull() ?: return false
        if (evidence.report.file != name) return false
        if (evidence.report.bytes < 0L || evidence.report.bytes > MAX_REPORT_BYTES) return false

        val bytes = try {
            readOwned(expectedPath(name), MAX_REPORT_BYTES, evidence.report.bytes, evidence.report.sha256)
        } catch (_: Exception) {
            null
        } ?: return false
        if (bytes.size.toLong() != evidence.report.bytes) return false
        if (sha256(bytes) != evidence.report.sha256) return false

        val report = try {
            JSON.decodeFromString<CheckReport>(bytes.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            return false
        }
        if (report.invocation != evidence.invocation) return false
        if (report.endedAtMillis != evidence.endedAtMillis) return false
        if (report.result.exitCode != evidence.exitCode) return false
        if (report.result.counts != evidence.counts) return false
        if (report.result.truncated != evidence.truncated) return false
        return true
    }

    /** The only path a report may be written to or read from. Names never come from stored text. */
    private fun expectedPath(name: String): Path {
        val resolved = root.resolve(name)
        check(resolved.parent == root && resolved.fileName.toString() == name) {
            "Report path escapes the report directory"
        }
        return resolved
    }

    /** Digest of the invocation identity, base64url so it is one safe path component. */
    private fun fileNameFor(invocation: CheckInvocation): String {
        val key = listOf(
            "check-report-v1",
            invocation.sessionId,
            invocation.taskId,
            invocation.attemptId,
            invocation.callId,
        )
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(JsonArray(key.map(::JsonPrimitive)).toString().toByteArray(Charsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest) + EXTENSION
    }

    private fun requireDirectory() {
        val attributes = Files.readAttributes(root, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        check(!attributes.isSymbolicLink && attributes.isDirectory) { "Report directory is not a plain directory" }
    }

    /**
     * Reads one report through a single handle. Returns null when the entry is missing, is not a
     * regular file, is too large, changed while reading, or does not match the expected size and
     * digest.
     */
    private fun readOwned(target: Path, limit: Long, expectedBytes: Long, expectedHash: String): ByteArray? {
        requireDirectory()
        val before = try {
            Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: java.io.IOException) {
            return null
        }
        if (before.isSymbolicLink || !before.isRegularFile) return null
        if (before.size() != expectedBytes || before.size() > limit) return null

        val content = try {
            FileChannel.open(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                // Re-check the path after opening to catch a swap between stat and open.
                val current = Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                val beforeKey = before.fileKey()
                val currentKey = current.fileKey()
                val swapped = current.isSymbolicLink || !current.isRegularFile ||
                    current.size() != before.size() ||
                    (beforeKey != null && currentKey != null && beforeKey != currentKey)
                if (swapped) null else readCapped(channel, limit)
            }
        } catch (_: java.io.IOException) {
            null
        } ?: return null
        if (content.size.toLong() != expectedBytes) return null
        if (sha256(content) != expectedHash) return null
        return content
    }

    /** Reads at most [limit] bytes; returns null when the file holds more than that. */
    private fun readCapped(channel: FileChannel, limit: Long): ByteArray? {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(64 * 1024)
        Channels.newInputStream(channel).use { stream ->
            while (true) {
                val read = stream.read(chunk)
                if (read < 0) break
                if (read == 0) continue
                if (out.size() + read.toLong() > limit) return null
                out.write(chunk, 0, read)
            }
        }
        return out.toByteArray()
    }

    private companion object {
        val JSON = Json { encodeDefaults = true; explicitNulls = true }
        const val MAX_REPORT_BYTES = 2L * 1024 * 1024
        const val EXTENSION = ".json"

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    }
}
