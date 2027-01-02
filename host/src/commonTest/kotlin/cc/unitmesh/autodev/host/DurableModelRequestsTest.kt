package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.ToolCall
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.durable.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class DurableModelRequestsTest {
    private val binding = ExecutionBinding("owner", "s", "worker", "/workspace")
    private val model = Model("fixture", "local", "test")

    @Test fun interruptedDispatchKeepsItsIdButLaterTurnsAndBranchesGetNewTasks() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val manager = SessionManager.inMemory(binding.workspace, "s")
        val oldLease = store.acquire("s", "a")
        store.bind(oldLease, DurableBinding("owner", "s", "worker", "/workspace"), manager.header)
        val root = manager.appendMessage(Message.user("hello").fields)
        val attempt = Attempt("s", "turn-1")
        val accepted = DurableSubmission("request-1", "hello", null).record(attempt, "pending")
        val checkpoint = buildJsonObject {
            putJsonObject("step") {
                put("purpose", "turn")
                put("leafId", root)
                put("provider", model.provider)
                put("model", model.id)
            }
            put("attemptNo", 1)
            put("generation", oldLease.token.value)
        }
        val prior = TaskRecord("model-1", "s", TaskKind.MODEL_REQUEST, attempt.id,
            replay = ReplayPolicy.SAFE, checkpoint = checkpoint, status = TaskStatus.RUNNING)
        store.commit(oldLease) {
            recordSubmission("request-1", accepted)
            putDocument(activeSubmission("s"), accepted)
            putTask(prior.copy(id = attempt.id, ownerTaskId = null, kind = TaskKind.EXTENSION))
            putTask(prior)
            putTask(prior.copy(id = "old-model", checkpoint = buildJsonObject { put("messages", 1) }))
        }
        oldLease.release()
        val lease = store.acquire("s", "b")
        val dispatches = mutableListOf<TaskRecord>()
        val host = ExecutionHost(binding, manager, model, ModelStream { _, _ ->
            dispatches += store.unfinishedTasks("s").single {
                it.kind == TaskKind.MODEL_REQUEST && it.status == TaskStatus.RUNNING
            }
            if (dispatches.size == 1) Message.assistant(model,
                listOf(ToolCall("call", "missing", buildJsonObject {}).fields), StopReason.TOOL_USE)
            else Message.assistant(model, listOf(textBlock("done")))
        }, emptyList(), Authorizer { Permission.Allow }, durable = DurableRuntime(store, lease))
        try {
            assertEquals(attempt, host.resume().attempt)
            assertEquals(TaskStatus.INTERRUPTED, store.lookupTask("s", "old-model")?.status)
            assertEquals(TaskStatus.COMPLETED, store.lookupTask("s", "model-1")?.status)
            assertEquals("model-1", dispatches.first().id)
            assertEquals(JsonPrimitive(2), dispatches.first().checkpoint["attemptNo"])
            assertEquals(JsonPrimitive(lease.token.value), dispatches.first().checkpoint["generation"])
            assertNull(host.resumeIfNeeded())
            host.prompt("new turn", "second")
            manager.branch(root)
            host.prompt("on a branch", "third")
            assertEquals(4, dispatches.size)
            assertEquals(4, dispatches.distinctBy { it.id }.size)
            assertEquals(4, dispatches.distinctBy { it.checkpoint["step"] }.size)
            assertTrue(store.unfinishedTasks("s").isEmpty())
        } finally {
            host.close()
            store.close()
        }
    }

    @Test fun cleanupRequiresMatchingArchivedOwnerAndSubmission() = runTest {
        MemoryDurableStore().use { store ->
            val lease = store.acquire("s", "worker")
            store.bind(lease, DurableBinding("owner", "s", "worker", "/workspace"),
                SessionManager.inMemory(binding.workspace, "s").header)
            val old = TaskRecord("model-1", "s", TaskKind.MODEL_REQUEST, "turn",
                replay = ReplayPolicy.SAFE, checkpoint = buildJsonObject {}, status = TaskStatus.REQUESTED)
            val owner = old.copy(id = "turn", ownerTaskId = null, kind = TaskKind.EXTENSION,
                status = TaskStatus.COMPLETED, checkpoint = buildJsonObject { put("attempt", "turn") })
            val submission = DurableSubmission("r", "hello", null)
            store.commit(lease) {
                putTask(old)
                putTask(owner.copy(status = TaskStatus.RUNNING))
                recordSubmission("r", submission.record(Attempt("s", "turn"), "completed"))
                retireSupersededModels("r", "turn")
                assertEquals(old, task(old.id))
                putTask(owner.copy(checkpoint = buildJsonObject { put("attempt", "turn"); put("requestId", "different") }))
                retireSupersededModels("r", "turn")
                assertEquals(old, task(old.id))
                putTask(owner)
                recordSubmission("r", submission.record(Attempt("s", "other"), "completed"))
                retireSupersededModels("r", "turn")
                assertEquals(old, task(old.id))
                recordSubmission("r", submission.record(Attempt("s", "turn"), "pending"))
                retireSupersededModels("r", "turn")
                assertEquals(old, task(old.id))
            }
        }
    }
}
