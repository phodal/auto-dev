package lab

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.provider.ModelStreams
import cc.unitmesh.autodev.coding.tools.FileOperations
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.durable.*
import cc.unitmesh.autodev.host.*
import cc.unitmesh.autodev.host.jvm.DurableSession
import cc.unitmesh.autodev.host.jvm.supervisor.*
import cc.unitmesh.autodev.host.jvm.toolsFrom
import cc.unitmesh.autodev.storage.postgres.PostgresDurableStore
import cc.unitmesh.autodev.worker.RemoteExecutionEnv
import cc.unitmesh.autodev.worker.defaultWorkerClient
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

private const val REQUEST = "request-1"
private const val BEFORE = "export const increment = n => n - 1;\n"
private const val AFTER = "export const increment = n => n + 1;\n"

/** Halt immediately after the real receipt transaction and before the tool result reaches the journal. */
private class CrashAfterReceipt(private val db: SessionInboxStore) : SessionInboxStore by db {
    override suspend fun <T> commit(lease: SessionLease, block: DurableTransaction.() -> T): T {
        var confirmed = false
        val result = db.commit(lease) {
            block().also { confirmed = receipts.any { it is ReceiptMutation.Complete } }
        }
        if (confirmed) {
            record("CONFIRMED")
            crash("receipt-before-tool-journal")
        }
        return result
    }
}

fun main(args: Array<String>) = runBlocking {
    val window = args.single().also { require(it in setOf("reserved", "written", "confirmed")) }
    val action = env("LAB_ACTION")
    val first = action == "start"
    val id = "agent-$window"
    val path = "$id.mjs"
    val spec = configuration(id)
    val prompt = "Use edit exactly once on the relative file $path. Replace the exact text `n - 1` " +
        "with `n + 1`. After a successful edit reply FIXED and stop. Do not call another tool."
    PostgresDurableStore.open(jdbc() + "&password=" + env("PGPASSWORD")).use { db ->
        val store = if (first && window == "confirmed") CrashAfterReceipt(db) else db
        val service = SessionSupervisor(store, HostFactory { loaded ->
            check(action != "check" && spec == loaded)
            val client = defaultWorkerClient()
            val remote = RemoteExecutionEnv(spec.target, env("LAB_WORKER"), client, env("AUTODEV4_WORKER_TOKEN"))
            val bounded = object : ExecutionEnv by remote {
                override val files = object : FileOperations by remote.files {
                    override suspend fun write(path: String, content: String, expectedContent: String?, context: OperationContext) {
                        record("WRITE_ATTEMPT")
                        check(first && path == "$id.mjs" && content == AFTER && expectedContent == BEFORE)
                        val receipt = checkNotNull(store.lookupReceipt(id, STABLE_OPERATION_ATTEMPT, context.callId))
                        check(receipt.result == null)
                        record("RESERVED")
                        if (window == "reserved") crash("reserved-before-write")
                        record("WRITE_DISPATCH")
                        remote.files.write(path, content, expectedContent, context)
                        record("WRITE_RETURN")
                        if (window == "written") crash("write-before-confirmation")
                    }
                }
            }
            val edit = toolsFrom(bounded, setOf(Effect.WRITE)).single { it.tool.name == "edit" }
            val model = localModel()
            val endpoint = ModelStreams.builtIn().boundTo(model)
            var calls = 0
            val stream = ModelStream { request, emit ->
                check(++calls == 1)
                if (!first) {
                    val result = request.messages.last { it.role == "toolResult" }
                    check(result.fields["isError"] != JsonPrimitive(true) && result.text.contains("Successfully replaced"))
                    record("REPLAYED_TOOL_RESULT")
                }
                record("MODEL_REQUEST")
                endpoint.stream(request, emit)
            }
            HostCapabilities(model, stream, listOf(edit), Authorizer { op ->
                if (op.toolName == "edit" && op.effect == Effect.WRITE && op.arguments["path"] == JsonPrimitive(path)) Permission.Allow
                else Permission.Deny("Only the assigned fixture is permitted")
            }, environment = bounded, options = buildJsonObject { put("temperature", 0.0); put("maxTokens", 512) },
                release = client::close)
        }, ttlMillis = 2_500)
        if (first) {
            service.provision(spec)
            service.submit(id, spec.principal, REQUEST, prompt)
            service.drainOnce()
            error("Missed edit crash boundary")
        }
        val stored = store.listReceipts(id).single()
        val previous = checkNotNull(store.findSubmission(id, REQUEST))
        if (action == "resume") {
            check(previous.string("status") == "pending")
            check(store.lookupTask(id, stored.callId)?.ownerTaskId == previous.string("attemptId"))
            record("VERIFY_ONLY")
            check(service.drainOnce() == 1)
        } else check(action == "check")
        val view = checkNotNull(service.status(id, spec.principal, REQUEST))
        val done = stored.result != null
        check(view.status == if (done) "COMPLETED" else "UNKNOWN")
        check(view.attemptId == previous.string("attemptId"))
        if (done) check("FIXED" in checkNotNull(view.answer) && store.unfinishedTasks(id).isEmpty())
        val journal = store.readEntries(id).mapNotNull { it.entry["message"] as? JsonObject }
        check(journal.count { it.string("role") == "user" } == 1)
        check(journal.count { it.string("role") == "toolResult" } == if (done) 1 else 0)
        check(store.listReceipts(id).single() == stored)
        check(service.submit(id, spec.principal, REQUEST, prompt) == view && service.drainOnce() == 0)
        val host = checkNotNull(store.findSubmission(id, REQUEST)).string("status")
        check(host == if (done) "completed" else "pending")
        if (!done) {
            // An explicitly opened legacy host must not bypass the supervisor's unknown-outcome gate.
            val binding = ExecutionBinding(spec.principal, id, spec.target, spec.workspace)
            DurableSession.open(store, binding, createIfMissing = false, owner = "legacy").use { opened ->
                val legacy = ExecutionHost(binding, opened.manager, localModel(), ModelStream { _, _ -> error("Unexpected retry") },
                    emptyList(), Authorizer { Permission.Deny("No tools") }, durable = DurableRuntime(store, opened.lease))
                try { check(runCatching { legacy.resume() }.exceptionOrNull() is SubmissionConflict) }
                finally { legacy.close() }
            }
        }
        record(if (action == "resume") "OUTCOME ${view.status}" else "STABLE ${view.status} $host")
    }
}
