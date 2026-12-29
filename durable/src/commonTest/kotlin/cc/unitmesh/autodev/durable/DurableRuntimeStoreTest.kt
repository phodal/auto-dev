package cc.unitmesh.autodev.durable

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DurableRuntimeStoreTest {
    @Test fun tasksMemosDocumentsAndSubmissionsSurviveCommit() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = store.acquire("sess1", "writer")
            store.bind(
                lease,
                DurableBinding("owner", "sess1", "local", "/workspace"),
                buildJsonObject {
                    put("type", "session")
                    put("id", "sess1")
                },
            )
            store.commit(lease) {
                putTask(
                    TaskRecord(
                        "tool-1", "sess1", TaskKind.TOOL_CALL, replay = ReplayPolicy.AT_MOST_ONCE,
                        checkpoint = buildJsonObject { put("call", "c1") }, status = TaskStatus.RUNNING,
                    )
                )
                putMemo(MemoKey("tool-1", "approve"), buildJsonObject { put("allow", true) })
                putMemo(MemoKey("tool-1", "approve"), buildJsonObject { put("allow", false) })
                putDocument(DocumentRef("note", "session", "n1"), buildJsonObject { put("text", "kept") })
                recordSubmission("req-1", buildJsonObject { put("text", "hello") })
            }
            assertEquals(1, store.unfinishedTasks("sess1").size)
            assertEquals(true, store.getMemo("sess1", MemoKey("tool-1", "approve"))!!["allow"].toString().contains("true"))
            assertNotNull(store.readDocument("sess1", DocumentRef("note", "session", "n1")))
            assertNotNull(store.findSubmission("sess1", "req-1"))
            StoreTaskRunner(store).cancelTree(lease, "tool-1")
            assertEquals(0, store.unfinishedTasks("sess1").size)
            assertNull(store.findSubmission("sess1", "missing"))
            val cursor = store.cursor("sess1")
            assertNotNull(cursor)
            assertEquals(0, cursor.journalSeq)
        }
    }

    @Test fun cancelTreeLeavesBackgroundTasksRunning() = runTest {
        MemoryDurableStore { 1_000 }.use { store ->
            val lease = store.acquire("sess1", "writer")
            store.bind(
                lease,
                DurableBinding("owner", "sess1", "local", "/workspace"),
                buildJsonObject {
                    put("type", "session")
                    put("id", "sess1")
                },
            )
            store.commit(lease) {
                putTask(
                    TaskRecord(
                        "turn-1", "sess1", TaskKind.EXTENSION, replay = ReplayPolicy.SAFE,
                        checkpoint = buildJsonObject { put("attempt", "turn-1") }, status = TaskStatus.RUNNING,
                    )
                )
                putTask(
                    TaskRecord(
                        "tool-1", "sess1", TaskKind.TOOL_CALL, ownerTaskId = "turn-1",
                        replay = ReplayPolicy.AT_MOST_ONCE,
                        checkpoint = buildJsonObject { put("call", "c1") }, status = TaskStatus.RUNNING,
                    )
                )
                putTask(
                    TaskRecord(
                        "compact-sess1", "sess1", TaskKind.COMPACTION, background = true,
                        replay = ReplayPolicy.SAFE,
                        checkpoint = buildJsonObject { put("background", true) }, status = TaskStatus.RUNNING,
                    )
                )
            }
            StoreTaskRunner(store).cancelTree(lease, "turn-1")
            val remaining = store.unfinishedTasks("sess1")
            assertEquals(listOf("compact-sess1"), remaining.map { it.id })
            assertEquals(TaskStatus.RUNNING, remaining.single().status)
        }
    }
}
