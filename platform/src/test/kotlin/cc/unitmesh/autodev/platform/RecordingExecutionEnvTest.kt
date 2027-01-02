package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.tools.FileOperations
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.coding.tools.ProcessOperations
import cc.unitmesh.autodev.coding.tools.SearchOperations
import cc.unitmesh.autodev.durable.MemoryInvocationStore
import cc.unitmesh.autodev.host.EnvironmentCapabilities
import cc.unitmesh.autodev.host.ExecutionEnv
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RecordingExecutionEnvTest {
    @Test fun processRecordsKeepBoundedSummaryAndRealExitCode() = runBlocking {
        val store = MemoryInvocationStore()
        val env = RecordingExecutionEnv(HugeOutputEnv(), store, "sess-rec", "agt-rec")
        val emitted = StringBuilder()
        val code = env.process!!.run("noisy", 5.0, OperationContext("call-rec", AbortSignal())) { emitted.append(it) }
        assertEquals(7, code)
        assertTrue(emitted.length > 512)
        val row = store.listBySession("sess-rec").single()
        assertEquals(7, row.exitCode)
        assertEquals(cc.unitmesh.autodev.durable.InvocationState.FAILED, row.state)
        assertTrue(row.outputSummary!!.length <= 513)
        assertEquals("agt-rec", row.agentId)
    }

    @Test fun nonZeroProcessExitIsStoredAsFailedWithExitCode() = runBlocking {
        val store = MemoryInvocationStore()
        val env = RecordingExecutionEnv(HugeOutputEnv(), store, "sess-fail", "agt-fail")
        val code = env.process!!.run("false", 5.0, OperationContext("call-fail", AbortSignal())) { }
        assertEquals(7, code)
        val row = store.listBySession("sess-fail").single()
        assertEquals(cc.unitmesh.autodev.durable.InvocationState.FAILED, row.state)
        assertEquals(7, row.exitCode)
        assertTrue(row.outputSummary!!.length <= 513)
    }

    private class HugeOutputEnv : ExecutionEnv {
        override val target = "local"
        override val capabilities = EnvironmentCapabilities.local
        override val files = object : FileOperations {
            override suspend fun read(path: String, context: OperationContext) = ""
            override suspend fun readBytes(path: String, context: OperationContext) = ByteArray(0)
            override suspend fun write(path: String, content: String, expectedContent: String?, context: OperationContext) = Unit
        }
        override val search = object : SearchOperations {
            override suspend fun list(path: String, context: OperationContext) = emptyList<cc.unitmesh.autodev.coding.tools.DirectoryEntry>()
            override suspend fun find(path: String, pattern: String, maxResults: Int, context: OperationContext) = emptyList<String>()
            override suspend fun grep(path: String, query: cc.unitmesh.autodev.coding.tools.GrepQuery, maxResults: Int, context: OperationContext) =
                emptyList<cc.unitmesh.autodev.coding.tools.GrepLine>()
        }
        override val process = ProcessOperations { _, _, _, emit ->
            emit("x".repeat(4_096))
            7
        }
    }
}
