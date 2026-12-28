package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.shell.ExecOptions
import cc.unitmesh.autodev.coding.shell.ExecResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JvmCommandExecutorTest {
    private fun inWorkspace(
        timeoutMs: Long = 20_000,
        block: suspend CoroutineScope.(Path, JvmCommandExecutor) -> Unit
    ) = runBlocking {
        val root = Files.createTempDirectory("autodev-exec").toRealPath()
        try {
            withTimeout(timeoutMs) { block(root, JvmCommandExecutor(root)) }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private suspend fun JvmCommandExecutor.bash(
        root: Path,
        script: String,
        options: ExecOptions = ExecOptions()
    ): ExecResult = execute(
        "/bin/bash",
        listOf("--noprofile", "--norc", "-c", script),
        root.toString(),
        options
    )

    private fun ExecResult.utf8Bytes(): Int =
        stdout.encodeToByteArray().size + stderr.encodeToByteArray().size

    @Test
    fun reportsSpawnErrorsInStderr() = inWorkspace { root, exec ->
        val result = exec.execute("pi-command-that-does-not-exist-11085", emptyList(), root.toString(), ExecOptions())
        assertEquals(1, result.code)
        assertFalse(result.killed)
        assertFalse(result.truncated)
        assertEquals("", result.stdout)
        assertTrue(result.stderr.isNotEmpty())
        assertContains(result.stderr, "No such file or directory")
    }

    @Test
    fun keepsStderrEmptyWhenACommandExitsSilently() = inWorkspace { root, exec ->
        val result = exec.execute("/usr/bin/false", emptyList(), root.toString(), ExecOptions())
        assertEquals(ExecResult("", "", 1, killed = false, truncated = false), result)
    }

    @Test
    fun rejectsNegativeMaxBufferInsteadOfAttemptingExecution() = inWorkspace { root, exec ->
        assertFailsWith<IllegalArgumentException> {
            exec.execute(
                "pi-command-that-does-not-exist-11360",
                emptyList(),
                root.toString(),
                ExecOptions(maxBuffer = -1)
            )
        }
    }

    @Test
    fun acceptsMaxBufferBoundaryZeroAndDefault() = inWorkspace { root, exec ->
        val zero = exec.execute("/usr/bin/true", emptyList(), root.toString(), ExecOptions(maxBuffer = 0))
        assertEquals(ExecResult("", "", 0, killed = false, truncated = false), zero)
        val defaultCap = exec.bash(root, "printf ok")
        assertEquals(ExecResult("ok", "", 0, killed = false, truncated = false), defaultCap)
    }

    @Test
    fun truncatesAllOutputWhenMaxBufferIsZero() = inWorkspace { root, exec ->
        val result = exec.bash(root, "printf x", ExecOptions(maxBuffer = 0))
        assertEquals("", result.stdout)
        assertEquals("", result.stderr)
        assertTrue(result.truncated)
        assertTrue(result.killed)
        assertTrue(result.code != 0)
    }

    @Test
    fun capsCombinedOutputAtMaxBufferAndTerminates() = inWorkspace { root, exec ->
        val script =
            "printf 'e%.0s' {1..600} >&2; printf 'o%.0s' {1..600}; " +
                "while true; do printf 'x%.0s' {1..1000}; sleep 0.01; done"
        val result = exec.bash(root, script, ExecOptions(maxBuffer = 1000))
        assertTrue(result.truncated)
        assertTrue(result.killed)
        assertTrue(result.code != 0)
        assertEquals(1000, result.utf8Bytes())
    }

    @Test
    fun keepsCompleteUtf8CharactersWhenCapped() = inWorkspace { root, exec ->
        data class Case(val redirect: String, val output: String, val maxBuffer: Int, val expected: String)
        val cases = listOf(
            Case("", "\\xe2\\x82\\xac", 1, ""),
            Case(" >&2", "\\xe2\\x82\\xac", 1, ""),
            Case("", "a\\xe2\\x82\\xac\\xf0\\x9f\\x99\\x82", 5, "a\u20AC"),
            Case(" >&2", "a\\xe2\\x82\\xac\\xf0\\x9f\\x99\\x82", 5, "a\u20AC")
        )
        for (case in cases) {
            val result = exec.bash(root, "printf '${case.output}'${case.redirect}", ExecOptions(maxBuffer = case.maxBuffer))
            val actual = if (case.redirect.isEmpty()) result.stdout else result.stderr
            assertEquals(case.expected, actual)
            assertTrue(result.truncated)
            assertTrue(result.killed)
            assertTrue(result.code != 0)
            assertTrue(result.utf8Bytes() <= case.maxBuffer)
            assertFalse('\uFFFD' in result.stdout || '\uFFFD' in result.stderr)
        }
    }

    @Test
    fun stillFlushesIncompleteUtf8AtNormalEofWhenNotTruncated() = inWorkspace { root, exec ->
        val result = exec.bash(root, "printf '\\xe2'; printf '\\xf0' >&2")
        assertEquals(ExecResult("\uFFFD", "\uFFFD", 0, killed = false, truncated = false), result)
    }

    @Test
    fun leavesOutputUpToMaxBufferUnchanged() = inWorkspace { root, exec ->
        val result = exec.bash(root, "printf 'a%.0s' {1..1000}", ExecOptions(maxBuffer = 1000))
        assertEquals(ExecResult("a".repeat(1000), "", 0, killed = false, truncated = false), result)
    }

    @Test
    fun returnsWhenAShellChildKeepsWritingAfterTheShellIsTerminated() = inWorkspace { root, exec ->
        val result = exec.execute("sh", listOf("-c", "yes; echo done"), root.toString(), ExecOptions(maxBuffer = 1000))
        assertTrue(result.killed)
        assertTrue(result.truncated)
        assertEquals("y\n".repeat(500), result.stdout)
    }

    @Test
    fun reportsSigtermCodeForTimeout() = inWorkspace { root, exec ->
        val result = exec.execute("/bin/sleep", listOf("30"), root.toString(), ExecOptions(timeout = 100))
        assertEquals(143, result.code)
        assertTrue(result.killed)
        assertFalse(result.truncated)
    }

    @Test
    fun reportsSigtermCodeForAbort() = inWorkspace { root, exec ->
        val signal = AbortSignal()
        val pending = async {
            exec.execute("/bin/sleep", listOf("30"), root.toString(), ExecOptions(signal = signal))
        }
        delay(100)
        signal.abort()
        val result = pending.await()
        assertEquals(143, result.code)
        assertTrue(result.killed)
        assertFalse(result.truncated)
    }

    @Test
    fun reportsSignalCodeWhenKilledBySomeoneElse() = inWorkspace { root, exec ->
        val result = exec.bash(root, "kill -KILL \$\$")
        assertEquals(137, result.code)
        assertFalse(result.killed)
        assertFalse(result.truncated)
    }

    @Test
    fun forceKillsACommandThatIgnoresSigterm() = inWorkspace(timeoutMs = 15_000) { root, exec ->
        val script = "trap '' TERM; printf xx; while true; do sleep 1; done"
        val result = exec.bash(root, script, ExecOptions(maxBuffer = 1))
        assertEquals("x", result.stdout)
        assertTrue(result.killed)
        assertTrue(result.truncated)
        assertTrue(result.code != 0)
    }

    @Test
    fun discardsPendingUtf8BytesWhenEitherStreamExceedsTheCap() = inWorkspace { root, exec ->
        for (stream in listOf("stdout", "stderr")) {
            val redirect = if (stream == "stderr") " >&2" else ""
            val result = exec.bash(root, "printf 'a\\xe2\\x82\\xac'$redirect", ExecOptions(maxBuffer = 3))
            val actual = if (stream == "stdout") result.stdout else result.stderr
            assertEquals("a", actual)
            assertTrue(result.truncated)
            assertTrue(result.killed)
            assertTrue(result.code != 0)
            assertTrue(result.utf8Bytes() <= 3)
            assertFalse('\uFFFD' in result.stdout || '\uFFFD' in result.stderr)
        }
    }

    @Test
    fun preservesArgvAndRejectsCwdOutsideWorkspace() = inWorkspace { root, exec ->
        Files.createDirectory(root.resolve("nested"))
        val printed = exec.execute(
            "/usr/bin/printf",
            listOf("%s", "a b; echo pwned"),
            "nested",
            ExecOptions()
        )
        assertEquals("a b; echo pwned", printed.stdout)
        assertEquals(0, printed.code)
        val outside = root.parent.toString()
        assertFailsWith<IllegalArgumentException> {
            exec.execute("/usr/bin/true", emptyList(), outside, ExecOptions())
        }
        assertFailsWith<IllegalArgumentException> {
            exec.execute("/usr/bin/true", emptyList(), "../", ExecOptions())
        }
    }

    @Test
    fun returnsAfterMainExitEvenIfDescendantHoldsStdout() = inWorkspace(timeoutMs = 3_000) { root, exec ->
        val result = exec.bash(root, "(sleep 8; echo late) & echo done")
        assertEquals(0, result.code)
        assertContains(result.stdout, "done")
        assertFalse(result.stdout.contains("late"))
    }

    @Test
    fun coroutineCancellationStopsTheProcess() = inWorkspace { root, exec ->
        val job = launch {
            exec.execute("/bin/sleep", listOf("30"), root.toString(), ExecOptions())
        }
        delay(100)
        job.cancel()
        val failure = runCatching { job.join() }.exceptionOrNull()
        assertTrue(job.isCancelled)
        assertTrue(failure == null || failure is CancellationException)
    }
}
