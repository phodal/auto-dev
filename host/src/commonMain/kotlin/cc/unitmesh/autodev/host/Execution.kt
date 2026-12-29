package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.ToolExecutionRefused
import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.coding.nested.withoutNestedToolScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** Captured by the host at session creation. No field comes from a model request. */
data class ExecutionBinding(
    val principal: String,
    val sessionId: String,
    val target: String,
    val workspace: String
) {
    init { require(listOf(principal, sessionId, target, workspace).all { it.isNotBlank() }) }
}

enum class Effect { READ, WRITE, PROCESS }

data class Registration(val tool: AgentTool, val effect: Effect, val version: String) {
    init { require(tool.name.isNotBlank() && version.isNotBlank()) }
}

data class OperationKey(val session: String, val attemptId: String, val callId: String) {
    init { require(session.isNotBlank() && attemptId.isNotBlank() && callId.isNotBlank()) }
}

data class Operation(
    val binding: ExecutionBinding,
    val key: OperationKey,
    val toolName: String,
    val version: String,
    val effect: Effect,
    val arguments: JsonObject
) {
    init { require(binding.sessionId == key.session) }
}

sealed interface Permission {
    data object Allow : Permission
    data class Deny(val reason: String) : Permission
}

fun interface Authorizer {
    suspend fun authorize(operation: Operation): Permission
}

sealed interface Receipt {
    data object Missing : Receipt
    data object Unknown : Receipt
    data object Conflict : Receipt
    data class Completed(val result: ToolResult) : Receipt
}

/**
 * claim() atomically reserves a missing key and returns the PREVIOUS state.
 * A reserved key remains unknown until a definitive result is recorded.
 * release() drops that reservation only when this exact operation is still unknown
 * and no result has been stored. Callers must not release after dispatching the tool.
 */
interface ReceiptStore {
    suspend fun lookup(operation: Operation): Receipt
    suspend fun claim(operation: Operation): Receipt
    suspend fun complete(operation: Operation, result: ToolResult)
    suspend fun release(operation: Operation) {
        throw UnsupportedOperationException("This store cannot release reservations")
    }
}

class MemoryReceiptStore : ReceiptStore {
    private data class Entry(val operation: Operation, val receipt: Receipt)
    private val records = mutableMapOf<OperationKey, Entry>()
    private val lock = Mutex()

    private fun previous(operation: Operation): Receipt {
        val entry = records[operation.key] ?: return Receipt.Missing
        return if (entry.operation != operation) Receipt.Conflict else entry.receipt
    }

    override suspend fun lookup(operation: Operation): Receipt = lock.withLock { previous(operation) }

    override suspend fun claim(operation: Operation): Receipt = lock.withLock {
        val state = previous(operation)
        if (state == Receipt.Missing) records[operation.key] = Entry(operation, Receipt.Unknown)
        state
    }

    override suspend fun complete(operation: Operation, result: ToolResult) = lock.withLock {
        check(previous(operation) == Receipt.Unknown) { "No matching outstanding operation" }
        records[operation.key] = Entry(operation, Receipt.Completed(result))
    }

    override suspend fun release(operation: Operation): Unit = lock.withLock {
        check(previous(operation) == Receipt.Unknown) { "No matching outstanding operation" }
        records.remove(operation.key)
    }
}

/** Bind permission checks to the final prepared arguments, including changes made by the before hook. */
internal fun Registration.bind(
    binding: ExecutionBinding,
    authorizer: Authorizer,
    receipts: ReceiptStore,
    currentAttempt: () -> String
): AgentTool = AgentTool(tool.declaration, tool.executionMode, tool.prepareRaw) { id, args, signal, update ->
    val attempt = currentAttempt()
    val operation = Operation(binding, OperationKey(binding.sessionId, attempt, id), tool.name, version, effect, args)
    val permission = try {
        withoutNestedToolScope { signal.awaitCallback { authorizer.authorize(operation) } }
    } catch (failure: ToolExecutionRefused) {
        throw failure
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        throw ToolExecutionRefused("Authorization failed", failure)
    }
    when (permission) {
        Permission.Allow -> Unit
        is Permission.Deny -> throw ToolExecutionRefused(permission.reason.ifBlank { "Permission denied" })
    }
    currentCoroutineContext().ensureActive()
    if (signal.aborted || currentAttempt() != attempt) throw ToolExecutionRefused("Operation aborted")
    if (effect == Effect.READ) return@AgentTool tool.execute(id, args, signal, update)

    when (val previous = withContext(NonCancellable) { withoutNestedToolScope { receipts.claim(operation) } }) {
        Receipt.Conflict -> throw ToolExecutionRefused("Operation id was already used with different arguments or execution scope")
        Receipt.Unknown -> throw ToolExecutionRefused("Operation outcome unknown. Reconcile the previous invocation before retrying.")
        is Receipt.Completed -> previous.result
        Receipt.Missing -> {
            try {
                currentCoroutineContext().ensureActive()
                if (signal.aborted || currentAttempt() != attempt) throw ToolExecutionRefused("Operation aborted")
            } catch (failure: Exception) {
                // Execute has not started, so dropping this intent cannot hide a side effect.
                withContext(NonCancellable) {
                    try {
                        withoutNestedToolScope { receipts.release(operation) }
                    } catch (_: Exception) {
                        // Keep the unknown intent so a retry cannot run.
                    }
                }
                throw failure
            }
            // A transport exception or lost process must leave an unknown receipt, never an implicit retry.
            try {
                val result = tool.execute(id, args, signal, update)
                withContext(NonCancellable) { withoutNestedToolScope { receipts.complete(operation, result) } }
                result
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                throw ToolExecutionRefused(failure.message ?: "Operation outcome unknown", failure)
            }
        }
    }
}
