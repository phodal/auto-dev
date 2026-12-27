package cc.unitmesh.autodev.coding.shell

import cc.unitmesh.autodev.coding.tools.ProcessOperations
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class ManualBashTest {
    @Test fun overlappingCommandsHaveIndependentLifetimes() = runTest {
        val runner = ManualBash()
        val gate = CompletableDeferred<Unit>()
        val operations = ProcessOperations { command, _, _, emit ->
            emit(command)
            if (command == "first") gate.await() else awaitCancellation()
            7
        }
        val recorded = mutableListOf<BashResult>()
        fun start(command: String) = async(start = CoroutineStart.UNDISPATCHED) {
            runner.executeBash(command, operations, record = { recorded.add(it) })
        }
        val first = start("first")
        val second = start("second")
        val third = start("third")
        gate.complete(Unit)
        assertEquals(BashResult("first", 7, false, false), first.await())
        assertTrue(runner.isBashRunning)
        runner.abortBash()
        assertEquals(BashResult("second", null, true, false), second.await())
        assertEquals(BashResult("third", null, true, false), third.await())
        assertEquals(3, recorded.size)
        assertFalse(runner.isBashRunning)
    }

    @Test fun splitTerminalSequencesAreRemovedBeforeStreaming() = runTest {
        val streamed = mutableListOf<String>()
        val result = ManualBash().executeBash("build", ProcessOperations { _, _, _, emit ->
            emit("a\u001b")
            emit("[31mb\u001b[0")
            emit("m\r\n\u001b]title\u001b")
            emit("\\c\u0000\t")
            emit("\u001b]" + "x".repeat(300))
            assertEquals(listOf("a", "b", "\n", "c\t", "]" + "x".repeat(300)), streamed)
            0
        }, onChunk = { streamed.add(it) })
        assertEquals(streamed.joinToString(""), result.output)
    }

    @Test fun lineTruncationSurvivesFailedLogWrites() = runTest {
        var discarded = false
        val runner = ManualBash {
            object : BashLog {
                override fun write(text: String) = error("disk full")
                override fun close(keep: Boolean): String? {
                    discarded = !keep
                    return null
                }
            }
        }
        val result = runner.executeBash("list", ProcessOperations { _, _, _, emit ->
            emit((1..3000).joinToString("\n"))
            0
        })
        assertTrue(discarded)
        assertTrue(result.truncated)
        assertNull(result.fullOutputPath)
        assertEquals("disk full", result.fullOutputError)
        assertEquals((1001..3000).joinToString("\n"), result.output)
    }

    @Test fun failedLaunchAndCallerCancellationDoNotJournal() = runTest {
        val runner = ManualBash()
        var records = 0
        val operations = ProcessOperations { command, _, _, _ ->
            if (command == "fail") error("launch failed")
            awaitCancellation()
        }
        assertFailsWith<IllegalStateException> {
            runner.executeBash("fail", operations, record = { records++ })
        }
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            runner.executeBash("wait", operations, record = { records++ })
        }
        job.cancelAndJoin()
        assertEquals(0, records)
        assertFalse(runner.isBashRunning)
    }
}
