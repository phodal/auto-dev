package cc.unitmesh.autodev.host.jvm

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Integration tests for [NodeTestRunner]. They start a real `node --test` child process inside a
 * snapshot produced by [GitCheckInputs.copy], and parse the real `node:test` reporter output.
 */
class NodeTestRunnerTest {
    private lateinit var workspace: Path
    private lateinit var repository: Path

    @BeforeTest
    fun setUp() {
        workspace = Files.createTempDirectory("autodev-node-runner").toRealPath()
        repository = Files.createDirectory(workspace.resolve("repo"))
        git("init", "--quiet", "-b", "main")
        git("config", "user.email", "fixture@example.test")
        git("config", "user.name", "Fixture")
        git("config", "commit.gpgsign", "false")
    }

    @AfterTest
    fun tearDown() {
        workspace.toFile().deleteRecursively()
    }

    private fun git(vararg arguments: String): String {
        val process = ProcessBuilder(listOf("git", "-C", repository.toString()) + arguments)
            .redirectErrorStream(true).start()
        process.outputStream.close()
        val output = process.inputStream.use { it.readAllBytes() }.toString(Charsets.UTF_8)
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed: $output" }
        return output
    }

    private fun write(relative: String, contents: String) {
        val path = repository.resolve(relative)
        Files.createDirectories(path.parent)
        Files.writeString(path, contents)
    }

    /** Commits the fixture and returns a fresh snapshot directory plus its artifact version. */
    private fun snapshot(): Pair<Path, ArtifactVersion> {
        git("add", "-A")
        git("commit", "--quiet", "--allow-empty", "-m", "fixture")
        val destination = Files.createTempDirectory(workspace, "snapshot-")
        val version = GitCheckInputs.copy(repository, destination)
        return destination to version
    }

    private fun run(runner: NodeTestRunner, snapshot: Path): CheckResult = runBlocking { runner.execute(snapshot) }

    @Test
    fun twoPassingNodeTestsAreCountedAsTwoPassed() {
        write(
            "sum.check.mjs",
            """
            import test from 'node:test';
            import assert from 'node:assert/strict';

            test('adds two numbers', () => {
              assert.equal(1 + 2, 3);
            });

            test('adds negative numbers', () => {
              assert.equal(-1 + -2, -3);
            });
            """.trimIndent(),
        )
        val (snapshot, _) = snapshot()
        val result = run(NodeTestRunner("sum.check.mjs"), snapshot)
        val counts = assertNotNull(result.counts, "node --test output must be parsed: ${result.output}")
        assertEquals(0, result.exitCode)
        assertEquals(2, counts.discovered)
        assertEquals(2, counts.executed)
        assertEquals(2, counts.passed)
        assertEquals(0, counts.failed)
        assertEquals(0, counts.skipped)
        assertTrue(counts.allPassed)
    }

    @Test
    fun emptySuiteDiscoversNothingAndIsNeverAPass() {
        write("empty.mjs", "export {};\n")
        val (snapshot, _) = snapshot()
        val result = run(NodeTestRunner("empty.mjs"), snapshot)
        assertEquals(0, result.exitCode)
        assertEquals(CheckCounts(0, 0, 0, 0, 0), result.counts, result.output)
    }

    @Test
    fun failingTestIsCountedAsFailed() {
        write(
            "failing.mjs",
            """
            import test from 'node:test';
            import assert from 'node:assert/strict';

            test('passes', () => {
              assert.equal(1, 1);
            });

            test('fails', () => {
              assert.equal(1, 2);
            });
            """.trimIndent(),
        )
        val (snapshot, _) = snapshot()
        val result = run(NodeTestRunner("failing.mjs"), snapshot)
        val counts = assertNotNull(result.counts, "failing output must still be parsed: ${result.output}")
        assertEquals(1, counts.failed)
        assertEquals(1, counts.passed)
        assertEquals(2, counts.discovered)
        assertEquals(1, result.exitCode)
        assertTrue(!counts.allPassed)
    }

    @Test
    fun skippedTestIsCountedAsSkippedAndNotPassed() {
        write(
            "skipped.mjs",
            """
            import test from 'node:test';
            import assert from 'node:assert/strict';

            test('runs', () => {
              assert.equal(1, 1);
            });

            test('skipped', { skip: true }, () => {
              assert.fail('must not run');
            });
            """.trimIndent(),
        )
        val (snapshot, _) = snapshot()
        val result = run(NodeTestRunner("skipped.mjs"), snapshot)
        val counts = assertNotNull(result.counts, "skipped output must be parsed: ${result.output}")
        assertEquals(2, counts.discovered)
        assertEquals(1, counts.executed)
        assertEquals(1, counts.passed)
        assertEquals(1, counts.skipped)
        assertTrue(!counts.allPassed)
    }

    @Test
    fun successTextWithoutRealTestsIsNotAPass() {
        // A program that prints a success message and exits zero is not a test run.
        write("noise.check.mjs", "console.log('tests passed successfully');\n")
        val (snapshot, _) = snapshot()
        val result = run(NodeTestRunner("noise.check.mjs"), snapshot)
        assertEquals(0, result.exitCode)
        assertEquals(CheckCounts(0, 0, 0, 0, 0), result.counts, result.output)
    }

    @Test
    fun unparsableOutputProducesNoCounts() {
        val target = repository.resolve("sum.check.mjs")
        assertNull(parseNodeReport("All checks passed", target, 0))
        assertNull(parseNodeReport("", target, 0))
        assertNull(parseNodeReport("""{"type":"test:pass","data":{"name":"fake"}}""", target, 0))
    }

    @Test
    fun runnerRunsInsideTheSnapshotNotTheLiveWorkspace() {
        write("probe.mjs", "import test from 'node:test';\nimport { readFileSync } from 'node:fs';\n" +
            "test('reads snapshot copy', () => { if (readFileSync('value.txt', 'utf8').trim() !== 'original') throw Error('wrong bytes'); });\n")
        write("value.txt", "original\n")
        val (snapshot, _) = snapshot()
        // Mutating the live repository after the copy must not change what the child reads.
        Files.writeString(repository.resolve("value.txt"), "mutated\n")
        val result = run(NodeTestRunner("probe.mjs"), snapshot)
        val counts = assertNotNull(result.counts, result.output)
        assertEquals(1, counts.discovered)
        assertEquals(1, counts.passed)
    }

    @Test
    fun structuredStdoutAndOldReportsDoNotSupplyCounts() {
        val fake = """{"summaries":[{"tests":2,"passed":2,"failed":0,"success":true}],"failures":[]}"""
        write("noise.mjs", "console.log('$fake');")
        write(".autodev-node-test-report.jsonl", fake)
        val (snapshot, _) = snapshot()
        val result = run(NodeTestRunner("noise.mjs"), snapshot)
        assertEquals(0, result.exitCode)
        assertEquals(CheckCounts(0, 0, 0, 0, 0), result.counts)
    }

    @Test
    fun suitesAndTodosAreNotAdditionalPasses() {
        write("suite.mjs", """
            import { describe, test } from 'node:test';
            describe('group', () => {
              test('runs', () => {});
              test.todo('pending');
            });
        """.trimIndent())
        val (snapshot, _) = snapshot()
        val result = run(NodeTestRunner("suite.mjs"), snapshot)
        assertEquals(CheckCounts(2, 1, 1, 0, 1), result.counts, result.output)
    }

    @Test
    fun boundedFailureDiagnosticsPreserveAllFailedCounts() {
        write("many.mjs", """
            import test from 'node:test';
            for (let i = 0; i < 21; i++) test('failure ' + i, () => { throw Error('x'.repeat(1200)); });
        """.trimIndent())
        val (snapshot, _) = snapshot()
        val result = run(NodeTestRunner("many.mjs"), snapshot)
        assertEquals(CheckCounts(21, 21, 0, 21, 0), result.counts)
        assertTrue(result.output.contains("\"diagnosticsTruncated\":true"))
        assertTrue(!result.truncated)
    }

    @Test
    fun aProcessThatTimesOutCannotProvidePassingCounts() {
        write("held.mjs", "import test from 'node:test'; test('held', () => new Promise(() => setInterval(() => {}, 1000)));")
        val (snapshot, _) = snapshot()
        val result = run(NodeTestRunner("held.mjs", timeoutMillis = 500), snapshot)
        assertNull(result.counts)
    }
}
