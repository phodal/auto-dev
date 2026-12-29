package cc.unitmesh.autodev.example

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.ToolCall
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.durable.DEFAULT_LEASE_TTL_MILLIS
import cc.unitmesh.autodev.durable.DocumentRef
import cc.unitmesh.autodev.durable.SessionLeaseHeldException
import cc.unitmesh.autodev.durable.TaskStatus
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.DurableRuntime
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionHost
import cc.unitmesh.autodev.host.Permission
import cc.unitmesh.autodev.host.Registration
import cc.unitmesh.autodev.host.STABLE_OPERATION_ATTEMPT
import cc.unitmesh.autodev.host.jvm.DurableSession
import cc.unitmesh.autodev.host.jvm.LocalChecks
import cc.unitmesh.autodev.host.jvm.VerificationStatus
import cc.unitmesh.autodev.host.jvm.localTools
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit

/**
 * Independent JVM entrypoint for the recoverable checks example.
 *
 * A parent process commits the first failing round with the real checks run, then
 * launches this worker in a fresh JVM for one of the modes: normal, fail, crash,
 * or recover. Completion is never inferred from the edit counter file. The
 * worker always reads the budget, receipt, and task state through the real store.
 */
object RepairWorker {
    private const val CRASH_TTL_MILLIS = 3_000L
    private const val SESSION = "example"
    private const val TARGET = "local-jvm"
    private const val REQUEST = "req-repair"
    private const val CALL = "call-edit-1"
    private const val PROMPT = "Fix sum.mjs so sum returns left + right."
    private val BUDGET = DocumentRef("example-budget", SESSION, "repair")
    private val model = Model("fixture", "local", "test")

    private fun args(multiply: Boolean): JsonObject = buildJsonObject {
        put("path", "sum.mjs")
        put("edits", buildJsonArray {
            add(buildJsonObject {
                put("oldText", "left - right")
                put("newText", if (multiply) "left * right" else "left + right")
            })
        })
    }

    private class Worker(
        val root: Path,
        val repo: Path,
        val mode: String,
        val store: SqliteDurableStore,
        val session: DurableSession,
        val openedAt: Long,
    ) {
        val edits: Path = root.resolve("edits.txt")

        // Count every scheduled edit dispatch as one appended byte.
        fun bump() = Files.write(
            edits, byteArrayOf('x'.code.toByte()),
            StandardOpenOption.CREATE, StandardOpenOption.APPEND,
        )

        suspend fun halt() {
            // External observations of the failure window, never inputs to recovery.
            val pending = checkNotNull(store.findSubmission(SESSION, REQUEST))
            val receipt = checkNotNull(store.lookupReceipt(SESSION, STABLE_OPERATION_ATTEMPT, CALL))
            check(pending.text("status") == "pending" && receipt.result == null)
            val task = checkNotNull(store.lookupTask(SESSION, CALL))
            check(task.ownerTaskId == pending.text("attemptId") && task.status == TaskStatus.RUNNING)
            check(session.lease.renew())
            val boundary = buildJsonObject {
                put("pid", ProcessHandle.current().pid())
                put("token", session.lease.token.value)
                put("expiresAtMillis", session.lease.expiresAtMillis)
                put("requestId", REQUEST)
                put("attemptId", task.ownerTaskId)
                put("callId", receipt.callId)
                put("toolStatus", task.status.name)
                put("unknown", true)
            }
            Files.writeString(root.resolve("boundary.json"), boundary.toString())
            println("BOUNDARY after-edit")
            System.out.flush()
            Runtime.getRuntime().halt(137)
        }

        // Only the edit tool is allowed; the tool set has no process effect at all.
        fun authorizer() = Authorizer { operation ->
            if (operation.binding == session.binding && operation.toolName == "edit" && operation.effect == Effect.WRITE &&
                operation.key.callId == CALL && operation.arguments == args(mode == "fail")) Permission.Allow
            else Permission.Deny("only edit is allowed in this example")
        }

        fun registrations(): List<Registration> {
            val edit = localTools(repo, setOf(Effect.WRITE)).single { it.tool.name == "edit" }
            val original = edit.tool
            val wrapped = AgentTool(
                original.declaration, original.executionMode, original.prepareRaw,
            ) { id, value, signal, update ->
                bump()
                val result = original.execute(id, value, signal, update)
                check(!result.isError)
                if (mode == "crash") halt()
                result
            }
            return listOf(Registration(wrapped, Effect.WRITE, edit.version))
        }

        // A new decision may consume one slot. Recovery only resumes an already reserved submission.
        suspend fun run() {
            val recovering = mode == "recover"
            val pending = if (recovering) {
                checkNotNull(store.findSubmission(SESSION, REQUEST)).also { check(it.text("status") == "pending") }
            } else null
            val previous = store.readDocument(SESSION, BUDGET)
            if (previous != null) {
                check(previous.text("requestId") == REQUEST && previous.getValue("used").jsonPrimitive.int == 1)
                if (!recovering) {
                    println("BUDGET exhausted")
                    return
                }
            } else {
                check(!recovering)
                val summary = LocalChecks(root.resolve("state"), session.binding).show()
                check(summary.verification == VerificationStatus.FAILED)
                store.commit(session.lease) {
                    check(document(BUDGET) == null)
                    putDocument(BUDGET, buildJsonObject {
                        put("requestId", REQUEST)
                        put("used", 1)
                        put("failedTaskId", checkNotNull(summary.selectedTaskId))
                        put("artifact", checkNotNull(summary.artifact).sha256)
                    })
                }
            }
            val stream = ModelStream { request, _ ->
                val result = request.messages.lastOrNull { it.role == "toolResult" }
                when {
                    recovering -> {
                        check(result != null && result.fields["isError"] == JsonPrimitive(true))
                        check(result.text.contains("unknown", ignoreCase = true))
                        Message.assistant(model, listOf(textBlock("recovered")))
                    }
                    result != null -> {
                        check(result.fields["isError"] != JsonPrimitive(true))
                        Message.assistant(model, listOf(textBlock("edited")))
                    }
                    else -> Message.assistant(model, listOf(ToolCall(CALL, "edit", args(mode == "fail")).fields),
                        StopReason.TOOL_USE)
                }
            }
            val host = ExecutionHost(
                session.binding, session.manager, model, stream, registrations(), authorizer(),
                durable = DurableRuntime(session.store, session.lease),
            )
            try {
                val result = host.prompt(PROMPT, REQUEST)
                check(!result.aborted && mode != "crash")
                if (pending != null) check(pending.text("attemptId") == result.attempt.id)
                check(store.lookupTask(SESSION, result.attempt.id)?.status == TaskStatus.COMPLETED)
                val receipt = checkNotNull(store.lookupReceipt(SESSION, STABLE_OPERATION_ATTEMPT, CALL))
                val task = checkNotNull(store.lookupTask(SESSION, CALL))
                check(task.ownerTaskId == result.attempt.id && (receipt.result == null) == recovering)
                check(task.status == if (recovering) TaskStatus.INTERRUPTED else TaskStatus.COMPLETED)
                val budget = checkNotNull(store.readDocument(SESSION, BUDGET))
                val report = buildJsonObject {
                    put("mode", mode)
                    put("pid", ProcessHandle.current().pid())
                    put("token", session.lease.token.value)
                    put("openedAtMillis", openedAt)
                    put("used", budget.getValue("used"))
                    put("requestId", REQUEST)
                    put("attemptId", result.attempt.id)
                    put("callId", CALL)
                    put("toolStatus", task.status.name)
                    put("unknown", receipt.result == null)
                }
                Files.writeString(root.resolve("repair.json"), report.toString())
            } finally {
                host.close()
            }
        }
    }

    @JvmStatic fun main(args: Array<String>) {
        val root = Path.of(args[0])
        val mode = args[1]
        require(mode in setOf("normal", "fail", "crash", "recover"))
        val repo = root.resolve("repo").toRealPath()
        val database = root.resolve("state/autodev.sqlite")
        val binding = ExecutionBinding(System.getProperty("user.name"), SESSION, TARGET, repo.toString())
        SqliteDurableStore.open(database).use { store ->
            runBlocking {
                openSession(store, binding, mode).use { session ->
                    Worker(root, repo, mode, store, session, System.currentTimeMillis()).run()
                }
            }
        }
    }

    // Poll only the lease conflict after a hard exit. No file or injected clock authorizes takeover.
    private suspend fun openSession(store: SqliteDurableStore, binding: ExecutionBinding, mode: String): DurableSession {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (true) {
            try {
                return DurableSession.open(store, binding, createIfMissing = false,
                    owner = "repair-${ProcessHandle.current().pid()}",
                    ttlMillis = if (mode == "crash") CRASH_TTL_MILLIS else DEFAULT_LEASE_TTL_MILLIS,
                )
            } catch (held: SessionLeaseHeldException) {
                // Only the lease conflict is retried; every other illegal state propagates unchanged.
                if (mode != "recover" || System.nanoTime() >= deadline) throw held
                delay(100)
            }
        }
    }
}
