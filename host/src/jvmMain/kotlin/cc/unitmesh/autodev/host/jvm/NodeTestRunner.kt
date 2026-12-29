package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.coding.shell.ExecOptions
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Base64

/** Runs one literal test file. The reporter lives in the parent Node process, outside the test module. */
class NodeTestRunner(file: String, private val timeoutMillis: Long = 120_000L) : CheckRunner {
    private val relative = Path.of(file).also {
        require(file.isNotBlank() && !it.isAbsolute && it.none { part -> part.toString() == ".." } &&
            file.none { ch -> ch in "*?[]{}\\" } && timeoutMillis > 0) { "Expected one relative test file" }
    }.normalize().joinToString("/")

    init { require(relative.isNotBlank()) { "Expected one relative test file" } }

    override val name = "node-test"
    override val command = listOf("node", "--test", "--test-reporter=$REPORTER", "--", "./$relative")

    override fun validate(snapshot: Path) {
        val file = JvmWorkspace(snapshot).resolve(relative)
        require(Files.isRegularFile(file, NOFOLLOW_LINKS) && file.toRealPath() == file) {
            "Missing test file in snapshot: $relative"
        }
    }

    override suspend fun execute(snapshot: Path): CheckResult {
        val target = JvmWorkspace(snapshot).resolve(relative)
        val result = JvmCommandExecutor(snapshot, inheritEnvironment = false).execute(
            command.first(), command.drop(1), ".", ExecOptions(timeout = timeoutMillis, maxBuffer = 128 * 1024),
        )
        val counts = if (result.killed || result.truncated) null else parseNodeReport(result.stdout, target, result.code)
        return CheckResult(result.code, counts, result.stdout + result.stderr, result.truncated)
    }

    private companion object {
        // Node 26 treats an empty file as one synthetic pass. Only a file summary proves callbacks ran.
        // Do not merge test stdout into the reporter channel, or read a file left by a previous run.
        val REPORTER = "data:text/javascript;base64," + Base64.getEncoder().encodeToString(
            """
            export default async function* (events) {
              const summaries = [], failures = [];
              let diagnosticsTruncated = false;
              for await (const { type, data } of events) {
                if (type === 'test:summary') {
                  const { tests, passed, failed, cancelled, skipped, todo } = data.counts;
                  summaries.push({ file: data.file ?? null, success: data.success, tests, passed, failed, cancelled, skipped, todo });
                }
                if (type === 'test:fail') {
                  const message = [data.name, data.details?.error?.message].join(' ');
                  if (failures.length >= 20 || message.length > 1000) diagnosticsTruncated = true;
                  if (failures.length < 20) failures.push(message.slice(0, 1000));
                }
              }
              yield JSON.stringify({ summaries, failures, diagnosticsTruncated }) + '\n';
            }
            """.trimIndent().encodeToByteArray(),
        )
    }
}

@Serializable
private data class NodeReport(
    val summaries: List<NodeSummary>, val failures: List<String>, val diagnosticsTruncated: Boolean,
)

@Serializable
private data class NodeSummary(
    val file: String?, val success: Boolean, val tests: Int, val passed: Int, val failed: Int,
    val cancelled: Int, val skipped: Int, val todo: Int,
)

internal fun parseNodeReport(stdout: String, target: Path, exit: Int): CheckCounts? {
    val rows = try { Json.decodeFromString<NodeReport>(stdout).summaries } catch (_: IllegalArgumentException) { return null }
    val total = rows.lastOrNull() ?: return null
    if (total.file != null || total.success != (exit == 0)) return null
    if (rows.size == 1 && total.success && total.tests == 1 && total.passed == 1) return CheckCounts(0, 0, 0, 0, 0)
    if (rows.size != 2 || rows.first() != total.copy(file = target.toString())) return null
    return with(total) {
        if (minOf(tests, passed, failed, skipped, todo, cancelled) < 0 ||
            passed.toLong() + failed + skipped + todo + cancelled != tests.toLong()) return null
        CheckCounts(tests, passed + failed, passed, failed, skipped + todo)
    }
}
