package cc.unitmesh.autodev.storage.postgres

import cc.unitmesh.autodev.durable.DurableBinding
import cc.unitmesh.autodev.durable.DurableReceipt
import cc.unitmesh.autodev.durable.MemoKey
import cc.unitmesh.autodev.durable.ReplayPolicy
import cc.unitmesh.autodev.durable.TaskKind
import cc.unitmesh.autodev.durable.TaskRecord
import cc.unitmesh.autodev.durable.TaskStatus
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PostgresContractTest {
    @Test fun schemaDeclaresLeaseJournalReceiptMemoAndTaskTables() {
        val ddl = PostgresSchema.statements.joinToString("\n")
        for (table in listOf("sessions", "journal", "receipts", "tasks", "memos", "documents", "submissions")) {
            assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS $table"), table)
        }
        assertTrue(ddl.contains("fencing_token"))
        assertTrue(ddl.contains("lease_owner"))
        assertTrue(PostgresDurableStore::class.java.interfaces.any { it.simpleName == "DurableStore" } ||
            DurableStoreName)
    }

    @Test fun livePostgresHonorsFencingAndIdempotentSubmissionWhenConfigured() = runTest {
        val url = System.getenv("AUTODEV_POSTGRES_URL").orEmpty()
        assumeTrue("Set AUTODEV_POSTGRES_URL to run the live PostgreSQL contract", url.isNotBlank())
        PostgresDurableStore.open(url).use { store ->
            val sessionId = "pg-sess-${System.nanoTime()}"
            val binding = DurableBinding("owner", sessionId, "local", "/workspace")
            val header = buildJsonObject {
                put("type", "session")
                put("id", sessionId)
                put("version", 3)
                put("cwd", "/workspace")
            }
            val first = store.acquire(sessionId, "writer-a", 30_000)
            store.bind(first, binding, header)
            store.commit(first) {
                appendEntry(buildJsonObject {
                    put("type", "custom")
                    put("id", "root")
                    put("parentId", JsonNull)
                    put("customType", "note")
                })
                select("root")
                putUnknownReceipt(DurableReceipt("durable", "c1", "sig", buildJsonObject { put("tool", "edit") }))
                putTask(
                    TaskRecord(
                        "tool-c1", sessionId, TaskKind.TOOL_CALL, replay = ReplayPolicy.AT_MOST_ONCE,
                        checkpoint = buildJsonObject { put("call", "c1") }, status = TaskStatus.RUNNING,
                    )
                )
                putMemo(MemoKey("tool-c1", "approve"), buildJsonObject { put("allow", true) })
                recordSubmission("req-1", buildJsonObject { put("text", "hello") })
            }
            assertEquals("root", store.load(sessionId)!!.leafId)
            assertNull(store.lookupReceipt(sessionId, "durable", "c1")!!.result)
            assertNotNull(store.getMemo(sessionId, MemoKey("tool-c1", "approve")))
            assertEquals("hello", store.findSubmission(sessionId, "req-1")!!["text"]!!.let { (it as JsonPrimitive).content })
            first.release()
            val second = store.acquire(sessionId, "writer-b", 30_000)
            assertFailsWith<IllegalStateException> {
                store.commit(first) { select("root") }
            }
            second.release()
        }
    }
}

private val DurableStoreName =
    cc.unitmesh.autodev.durable.DurableStore::class.java.isAssignableFrom(PostgresDurableStore::class.java)
