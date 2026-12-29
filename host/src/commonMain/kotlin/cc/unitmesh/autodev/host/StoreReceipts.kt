package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.durable.DurableReceipt
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Persist WRITE/PROCESS receipts in the durable store so recovery can reuse them after a restart. */
internal class StoreReceipts(
    private val durable: DurableRuntime,
    private val binding: ExecutionBinding,
) : ReceiptStore {
    private fun previous(operation: Operation, stored: DurableReceipt?): Receipt {
        require(operation.binding == binding) { "Operation belongs to a different execution scope" }
        if (stored == null) return Receipt.Missing
        if (stored.signature != operation.storeSignature()) return Receipt.Conflict
        val result = stored.result ?: return Receipt.Unknown
        return Receipt.Completed(ToolResult(result))
    }

    override suspend fun lookup(operation: Operation): Receipt =
        previous(operation, durable.store.lookupReceipt(binding.sessionId, operation.key.attemptId, operation.key.callId))

    override suspend fun claim(operation: Operation): Receipt = withContext(NonCancellable) {
        require(operation.binding == binding) { "Operation belongs to a different execution scope" }
        previous(
            operation,
            durable.store.claimReceipt(
                durable.lease,
                DurableReceipt(
                    operation.key.attemptId, operation.key.callId, operation.storeSignature(),
                    operation.storeIntent(),
                ),
            ),
        )
    }

    override suspend fun complete(operation: Operation, result: ToolResult) = withContext(NonCancellable) {
        val stored = checkNotNull(
            durable.store.lookupReceipt(binding.sessionId, operation.key.attemptId, operation.key.callId)
        ) { "No matching outstanding operation" }
        check(lookup(operation) == Receipt.Unknown) { "No matching outstanding operation" }
        durable.store.commit(durable.lease) {
            completeReceipt(operation.key.attemptId, operation.key.callId, stored.signature, result.fields)
        }
    }

    override suspend fun release(operation: Operation) = withContext(NonCancellable) {
        val stored = checkNotNull(
            durable.store.lookupReceipt(binding.sessionId, operation.key.attemptId, operation.key.callId)
        ) { "No matching outstanding operation" }
        check(lookup(operation) == Receipt.Unknown) { "No matching outstanding operation" }
        durable.store.commit(durable.lease) {
            releaseReceipt(operation.key.attemptId, operation.key.callId, stored.signature)
        }
    }
}

internal fun Operation.storeSignature(): String = buildJsonObject {
    put("principal", binding.principal)
    put("target", binding.target)
    put("workspace", binding.workspace)
    put("tool", toolName)
    put("version", version)
    put("effect", effect.name)
    put("arguments", canonicalJson(arguments))
}.let(::canonicalJson).toString()

internal fun Operation.storeIntent() = buildJsonObject {
    put("attempt", key.attemptId)
    put("call", key.callId)
    put("tool", toolName)
    put("arguments", canonicalJson(arguments))
    put("signature", storeSignature())
}

internal fun canonicalJson(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.entries.sortedBy { it.key }.associate { it.key to canonicalJson(it.value) })
    is JsonArray -> JsonArray(value.map(::canonicalJson))
    else -> value
}
