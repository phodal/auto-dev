package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.durable.*
import cc.unitmesh.autodev.durable.DocumentRef
import cc.unitmesh.autodev.host.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

internal fun ExecutionBinding.durable() = DurableBinding(principal, sessionId, target, workspace)

internal fun canonicalJson(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonicalJson(it.value) })
    is JsonArray -> JsonArray(value.map(::canonicalJson))
    else -> value
}

internal fun Operation.receiptSignature() = buildJsonObject {
    put("principal", binding.principal)
    put("target", binding.target)
    put("workspace", binding.workspace)
    put("tool", toolName)
    put("version", version)
    put("effect", effect.name)
    put("arguments", canonicalJson(arguments))
}.let(::canonicalJson).toString()

internal fun Operation.fileReceiptSignature(): String {
    val key = java.security.MessageDigest.getInstance("SHA-256")
        .digest(JsonArray(listOf(key.session, key.attemptId, key.callId).map(::JsonPrimitive)).toString().encodeToByteArray())
        .toHexString()
    return java.security.MessageDigest.getInstance("SHA-256").digest(
        buildJsonObject {
            put("id", key)
            put("principal", binding.principal)
            put("target", binding.target)
            put("workspace", binding.workspace)
            put("tool", toolName)
            put("version", version)
            put("effect", effect.name)
            put("arguments", canonicalJson(arguments))
        }.toString().encodeToByteArray()
    ).toHexString()
}

internal fun Operation.matchesReceipt(stored: DurableReceipt): Boolean =
    stored.signature == receiptSignature() || stored.signature == fileReceiptSignature()

internal fun Operation.intentRecord() = buildJsonObject {
    put("attempt", key.attemptId)
    put("call", key.callId)
    put("tool", toolName)
    put("signature", receiptSignature())
}

/** Host adapter that journals, selects, and stores receipts through a fenced [DurableStore]. */
class DurableSession private constructor(
    val binding: ExecutionBinding,
    val store: DurableStore,
    val lease: SessionLease,
    val manager: SessionManager,
    val receipts: ReceiptStore,
    private val heartbeat: AutoCloseable?,
) : AutoCloseable {
    companion object {
        fun open(
            store: DurableStore,
            binding: ExecutionBinding,
            createIfMissing: Boolean = true,
            owner: String,
            ttlMillis: Long = DEFAULT_LEASE_TTL_MILLIS,
            heartbeat: ((SessionLease) -> AutoCloseable)? = null,
        ): DurableSession = runBlocking {
            val lease = store.acquire(binding.sessionId, owner, ttlMillis)
            try {
                val loaded = store.load(binding.sessionId)
                val manager = if (loaded == null) {
                    require(createIfMissing) { "Session not found" }
                    SessionManager.inMemory(binding.workspace, binding.sessionId).also { created ->
                        store.bind(lease, binding.durable(), created.header)
                    }
                } else {
                    require(loaded.binding == binding.durable()) {
                        "Session belongs to a different principal or execution target"
                    }
                    validateJournal(binding.sessionId, loaded.header, loaded.entries)
                    SessionManager.inMemory(
                        binding.workspace, binding.sessionId, listOf(loaded.header) + loaded.entries
                    ).also { restored ->
                        when (val leaf = loaded.leafId) {
                            null -> if (restored.leafId != null) restored.resetLeaf()
                            else -> if (restored.leafId != leaf) restored.branch(leaf)
                        }
                    }
                }
                manager.attachJournal(
                    select = { leaf ->
                        runBlocking {
                            store.commit(lease) { select(leaf) }
                        }
                    },
                    write = { entry ->
                        runBlocking {
                            store.commit(lease) {
                                appendEntry(entry)
                                select(entry["id"]!!.jsonPrimitive.content)
                            }
                        }
                    },
                    commit = { entries, leaf ->
                        runBlocking {
                            store.commit(lease) {
                                for (entry in entries) appendEntry(entry)
                                select(leaf)
                            }
                        }
                    },
                )
                DurableSession(
                    binding, store, lease, manager,
                    DurableReceiptStore(store, lease, binding),
                    heartbeat?.invoke(lease),
                )
            } catch (failure: Throwable) {
                try {
                    lease.release()
                } catch (_: Exception) {
                }
                throw failure
            }
        }
    }

    override fun close() {
        heartbeat?.close()
        runBlocking { lease.release() }
    }
}

internal class DurableReceiptStore(
    private val store: DurableStore,
    private val lease: SessionLease,
    private val binding: ExecutionBinding,
) : ReceiptStore {
    private fun previous(operation: Operation, stored: DurableReceipt?): Receipt {
        require(operation.binding == binding) { "Operation belongs to a different execution scope" }
        if (stored == null) return Receipt.Missing
        if (!operation.matchesReceipt(stored)) return Receipt.Conflict
        val result = stored.result ?: return Receipt.Unknown
        return Receipt.Completed(ToolResult(result))
    }

    override suspend fun lookup(operation: Operation): Receipt = withContext(Dispatchers.Default) {
        previous(operation, store.lookupReceipt(binding.sessionId, operation.key.attemptId, operation.key.callId))
    }

    override suspend fun claim(operation: Operation): Receipt = withContext(NonCancellable) {
        require(operation.binding == binding) { "Operation belongs to a different execution scope" }
        previous(
            operation,
            store.claimReceipt(
                lease,
                DurableReceipt(
                    operation.key.attemptId, operation.key.callId, operation.receiptSignature(),
                    operation.intentRecord(),
                ),
            ),
        )
    }

    override suspend fun complete(operation: Operation, result: ToolResult) = withContext(NonCancellable) {
        val stored = checkNotNull(store.lookupReceipt(binding.sessionId, operation.key.attemptId, operation.key.callId)) {
            "No matching outstanding operation"
        }
        check(lookup(operation) == Receipt.Unknown) { "No matching outstanding operation" }
        store.commit(lease) {
            completeReceipt(operation.key.attemptId, operation.key.callId, stored.signature, result.fields)
            putDocument(
                DocumentRef("tool-result", binding.sessionId, operation.key.callId),
                result.fields,
            )
        }
    }

    override suspend fun release(operation: Operation) = withContext(NonCancellable) {
        val stored = checkNotNull(store.lookupReceipt(binding.sessionId, operation.key.attemptId, operation.key.callId)) {
            "No matching outstanding operation"
        }
        check(lookup(operation) == Receipt.Unknown) { "No matching outstanding operation" }
        store.commit(lease) {
            releaseReceipt(operation.key.attemptId, operation.key.callId, stored.signature)
        }
    }
}
