package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.tools.OperationContext
import kotlinx.coroutines.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class JvmProcessOperationsTest {
    private val context = OperationContext("shell", AbortSignal())

    private fun inWorkspace(block: suspend CoroutineScope.(Path, JvmProcessOperations) -> Unit) = runBlocking {
        val root = Files.createTempDirectory("autodev-shell").toRealPath()
        try {
            withTimeout(10_000) { block(root, JvmProcessOperations(root)) }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun workingDirectoryExitStatusStdinAndEnvironment() = inWorkspace { root, shell ->
        val output = StringBuilder()
        val code = shell.run(
            "pwd -P; if read -r line; then exit 1; fi; " +
                "printf '%s' \"\${HOME-unset}/\${BASH_ENV-unset}/\${GITHUB_TOKEN-unset}\"; exit 23",
            null, context
        ) { output.append(it) }
        assertEquals(23, code)
        assertEquals("$root\nunset/unset/unset", output.toString())
    }

    @Test
    fun drainsBothStreamsWithoutSplittingUtf8OrSurrogatePairs() = inWorkspace { _, shell ->
        val output = StringBuilder()
        val command = """
            printf '%8191s' ''
            printf '\360\237'
            sleep 0.05
            printf '\230\200' >&2
            printf '%131072s' '' >&2
            printf '\344\270\255'
        """.trimIndent()
        val code = shell.run(command, 5.0, context) { chunk ->
            assertTrue(chunk.length in 1..8192)
            assertTrue(Charsets.UTF_8.newEncoder().canEncode(chunk))
            output.append(chunk)
        }
        assertEquals(0, code)
        assertEquals(" ".repeat(8191) + "\uD83D\uDE00" + " ".repeat(131072) + "\u4E2D", output.toString())
    }

    private val child = "sleep 30 & echo $! > child.pid; printf ready; wait"

    private suspend fun assertChildStopped(root: Path) {
        val pid = Files.readString(root.resolve("child.pid")).trim().toLong()
        withTimeout(2000) {
            while (ProcessHandle.of(pid).map { it.isAlive }.orElse(false)) delay(10)
        }
    }

    @Test
    fun timeoutStopsSilentChildAndIsAnOrdinaryFailure() = inWorkspace { root, shell ->
        val failure = assertFailsWith<IllegalStateException> {
            shell.run(child, 1.0, context) {}
        }
        assertFalse(failure is CancellationException)
        assertContains(failure.message.orEmpty(), "timed out")
        assertChildStopped(root)
    }

    @Test
    fun coroutineCancellationStopsTreeWhileConsumerIsSuspended() = inWorkspace { root, shell ->
        val started = CompletableDeferred<Unit>()
        val job = launch {
            shell.run(child, null, context) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertChildStopped(root)
    }

    @Test
    fun signalAbortStopsTreeAndPreventsSubsequentLaunch() = inWorkspace { root, shell ->
        assertFailsWith<IllegalStateException> {
            shell.run(child, null, context) { context.signal.abort() }
        }
        assertChildStopped(root)
        assertFailsWith<IllegalStateException> {
            shell.run("touch unexpected", null, context) {}
        }
        assertFalse(Files.exists(root.resolve("unexpected")))
    }
}
