package cc.unitmesh.autodev.storage.sqlite

import cc.unitmesh.autodev.durable.InvocationState
import cc.unitmesh.autodev.durable.WorkerInvocation
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class SqliteInvocationStoreTest {
    @Test fun reopenMarksRunningInvocationsUnknown() = runTest {
        val dir = Files.createTempDirectory("invocation-store")
        val file = dir.resolve("invocations.db")
        SqliteInvocationStore.open(file).use { store ->
            store.start(
                WorkerInvocation(
                    invocationId = "inv-live",
                    sessionId = "sess",
                    agentId = "agt",
                    kind = "process.run",
                    state = InvocationState.RUNNING,
                    inputSummary = "sleep 10",
                    startedAtMillis = 10,
                )
            )
        }
        SqliteInvocationStore.open(file).use { store ->
            assertEquals(1, store.recoverInFlight(20))
            val row = store.get("inv-live")!!
            assertEquals(InvocationState.UNKNOWN, row.state)
            assertEquals("agt", store.listByAgent("agt").single().agentId)
            assertEquals("sess", store.listBySession("sess").single().sessionId)
        }
        dir.toFile().deleteRecursively()
    }
}
