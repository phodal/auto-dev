package cc.unitmesh.autodev.storage.postgres

import cc.unitmesh.autodev.durable.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import kotlin.time.Clock

/**
 * PostgreSQL DurableStore. Live connections are optional: callers that only need the
 * contract can inspect [PostgresSchema] without a database.
 */
class PostgresDurableStore private constructor(
    private val connection: Connection,
    private val nowMillis: () -> Long,
) : DurableStore {
    private inner class Lease(
        override val sessionId: String,
        override val owner: String,
        override val token: FencingToken,
        expiresAtMillis: Long,
        private val ttlMillis: Long,
    ) : SessionLease {
        override var expiresAtMillis: Long = expiresAtMillis
            private set
        private var released = false

        override suspend fun renew(): Boolean = exclusive {
            if (released) return@exclusive false
            transaction {
                val session = readSession(sessionId, lock = true) ?: return@transaction false
                if (!session.holds(owner, token, nowMillis())) return@transaction false
                val expiry = nowMillis() + ttlMillis
                connection.prepareStatement(
                    "UPDATE sessions SET lease_expires_at = ? WHERE session_id = ? AND fencing_token = ? AND lease_owner = ?"
                ).use { statement ->
                    statement.setLong(1, expiry)
                    statement.setString(2, sessionId)
                    statement.setLong(3, token.value)
                    statement.setString(4, owner)
                    check(statement.executeUpdate() == 1) { "Stale fencing token" }
                }
                expiresAtMillis = expiry
                true
            }
        }

        override suspend fun release() = exclusive {
            if (!released) {
                connection.prepareStatement(
                    "UPDATE sessions SET lease_owner = NULL, lease_expires_at = 0 WHERE session_id = ? AND fencing_token = ? AND lease_owner = ?"
                ).use { statement ->
                    statement.setString(1, sessionId)
                    statement.setLong(2, token.value)
                    statement.setString(3, owner)
                    statement.executeUpdate()
                }
            }
            released = true
        }
    }

    private data class SessionRow(
        val sessionId: String,
        val principal: String?,
        val target: String?,
        val workspace: String?,
        val header: JsonObject?,
        val leafId: String?,
        val fencingToken: Long,
        val leaseOwner: String?,
        val leaseExpiresAt: Long,
        val seq: Long,
    ) {
        fun holds(owner: String, token: FencingToken, now: Long) =
            leaseOwner == owner && fencingToken == token.value && leaseExpiresAt > now

        fun binding() = DurableBinding(
            checkNotNull(principal), sessionId, checkNotNull(target), checkNotNull(workspace)
        )
    }

    companion object {
        fun open(url: String, nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() }): PostgresDurableStore {
            Class.forName("org.postgresql.Driver")
            val connection = DriverManager.getConnection(url)
            try {
                connection.autoCommit = true
                connection.createStatement().use { statement ->
                    for (sql in PostgresSchema.statements) statement.execute(sql)
                }
                return PostgresDurableStore(connection, nowMillis)
            } catch (failure: Throwable) {
                try {
                    connection.close()
                } catch (_: Exception) {
                }
                throw failure
            }
        }
    }

    private val mutex = Mutex()
    private var closed = false

    override suspend fun acquire(sessionId: String, owner: String, ttlMillis: Long): SessionLease = exclusive {
        require(sessionId.isNotBlank() && owner.isNotBlank() && ttlMillis > 0)
        transaction {
            connection.prepareStatement(
                "INSERT INTO sessions(session_id) VALUES (?) ON CONFLICT (session_id) DO NOTHING"
            ).use { statement ->
                statement.setString(1, sessionId)
                statement.executeUpdate()
            }
            val session = checkNotNull(readSession(sessionId, lock = true))
            val now = nowMillis()
            val held = session.leaseOwner != null && session.leaseExpiresAt > now
            if (held && session.leaseOwner != owner) throw SessionLeaseHeldException()
            val token = session.fencingToken + 1
            val expiry = now + ttlMillis
            connection.prepareStatement(
                "UPDATE sessions SET fencing_token = ?, lease_owner = ?, lease_expires_at = ? WHERE session_id = ?"
            ).use { statement ->
                statement.setLong(1, token)
                statement.setString(2, owner)
                statement.setLong(3, expiry)
                statement.setString(4, sessionId)
                check(statement.executeUpdate() == 1)
            }
            Lease(sessionId, owner, FencingToken(token), expiry, ttlMillis)
        }
    }

    override suspend fun bind(lease: SessionLease, binding: DurableBinding, header: JsonObject) = exclusive {
        require(binding.sessionId == lease.sessionId) { "Session does not belong to the bound execution target" }
        validateJournal(binding.sessionId, header, emptyList())
        transaction {
            val session = writable(lease)
            if (session.principal == null) {
                connection.prepareStatement(
                    "UPDATE sessions SET principal = ?, target = ?, workspace = ?, header_json = ? WHERE session_id = ? AND fencing_token = ?"
                ).use { statement ->
                    statement.setString(1, binding.principal)
                    statement.setString(2, binding.target)
                    statement.setString(3, binding.workspace)
                    statement.setString(4, header.toString())
                    statement.setString(5, binding.sessionId)
                    statement.setLong(6, lease.token.value)
                    check(statement.executeUpdate() == 1) { "Stale fencing token" }
                }
            } else {
                require(session.binding() == binding && session.header == header) {
                    "Session belongs to a different principal or execution target"
                }
            }
        }
    }

    override suspend fun cursor(sessionId: String): SessionCursor? = exclusive {
        transaction {
            val session = readSession(sessionId, lock = true) ?: return@transaction null
            if (session.principal == null || session.header == null) return@transaction null
            SessionCursor(session.seq, session.leafId, readMaxSeq(sessionId))
        }
    }

    override suspend fun load(sessionId: String): DurableSnapshot? = exclusive {
        transaction {
            val session = readSession(sessionId, lock = true) ?: return@transaction null
            if (session.principal == null || session.header == null) return@transaction null
            val stored = readStoredEntries(sessionId)
            DurableSnapshot(
                session.binding(), session.header, stored.map { it.entry }, session.leafId, session.seq,
                stored.lastOrNull()?.seq ?: 0,
            )
        }
    }

    override suspend fun readEntries(sessionId: String, fromSeq: Long): List<StoredEntry> = exclusive {
        connection.prepareStatement(
            "SELECT seq, payload FROM journal WHERE session_id = ? AND seq > ? ORDER BY seq"
        ).use { statement ->
            statement.setString(1, sessionId)
            statement.setLong(2, fromSeq)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(StoredEntry(rows.getLong(1), Json.parseToJsonElement(rows.getString(2)).jsonObject))
                    }
                }
            }
        }
    }

    override suspend fun lookupReceipt(sessionId: String, attemptId: String, callId: String): DurableReceipt? =
        exclusive { readReceipt(sessionId, attemptId, callId) }

    override suspend fun claimReceipt(lease: SessionLease, receipt: DurableReceipt): DurableReceipt? = exclusive {
        transaction {
            val session = writable(lease)
            check(session.principal != null) { "Session is not bound" }
            val existing = readReceipt(lease.sessionId, receipt.attemptId, receipt.callId)
            if (existing == null) {
                connection.prepareStatement(
                    "INSERT INTO receipts(session_id, attempt_id, call_id, signature, intent_json, result_json) VALUES (?, ?, ?, ?, ?, NULL)"
                ).use { statement ->
                    statement.setString(1, lease.sessionId)
                    statement.setString(2, receipt.attemptId)
                    statement.setString(3, receipt.callId)
                    statement.setString(4, receipt.signature)
                    statement.setString(5, receipt.intent.toString())
                    statement.executeUpdate()
                }
            }
            existing
        }
    }

    override suspend fun <T> commit(lease: SessionLease, block: DurableTransaction.() -> T): T = exclusive {
        transaction {
            val session = writable(lease)
            check(session.principal != null) { "Session is not bound" }
            val transaction = DurableTransaction()
            val value = transaction.collect(
                lease.sessionId,
                { readTask(lease.sessionId, it) },
                { readActiveTasks(lease.sessionId) },
                { readDocumentRow(lease.sessionId, it) },
                { readSubmission(lease.sessionId, it) },
                block,
            )
            apply(lease, transaction)
            value
        }
    }

    override suspend fun lookupTask(sessionId: String, taskId: String): TaskRecord? =
        exclusive { readTask(sessionId, taskId) }

    private fun readTask(sessionId: String, taskId: String): TaskRecord? =
        connection.prepareStatement("SELECT * FROM tasks WHERE session_id = ? AND task_id = ?").use { statement ->
            statement.setString(1, sessionId)
            statement.setString(2, taskId)
            statement.executeQuery().use { rows -> if (rows.next()) rows.toTask() else null }
        }

    override suspend fun unfinishedTasks(sessionId: String): List<TaskRecord> = exclusive { readActiveTasks(sessionId) }

    private fun readActiveTasks(sessionId: String): List<TaskRecord> =
        connection.prepareStatement(
            "SELECT * FROM tasks WHERE session_id = ? AND status NOT IN ('COMPLETED', 'INTERRUPTED', 'CANCELLED')"
        ).use { statement ->
            statement.setString(1, sessionId)
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.toTask()) } }
        }

    override suspend fun findSubmission(sessionId: String, requestId: String): JsonObject? = exclusive {
        readSubmission(sessionId, requestId)
    }

    private fun readSubmission(sessionId: String, requestId: String): JsonObject? =
        readJson("SELECT payload_json FROM submissions WHERE session_id = ? AND request_id = ?", sessionId, requestId)

    override suspend fun requestIdForAttempt(sessionId: String, attemptId: String): String? = exclusive {
        connection.prepareStatement(
            "SELECT request_id FROM submissions WHERE session_id = ? AND payload_json::jsonb ->> 'attemptId' = ? LIMIT 2"
        ).use { statement ->
            statement.setString(1, sessionId)
            statement.setString(2, attemptId)
            statement.executeQuery().use { rows ->
                if (rows.next()) rows.getString(1).takeUnless { rows.next() } else null
            }
        }
    }

    override suspend fun getMemo(sessionId: String, key: MemoKey): JsonObject? = exclusive {
        connection.prepareStatement(
            "SELECT value_json FROM memos WHERE session_id = ? AND task_id = ? AND name = ?"
        ).use { statement ->
            statement.setString(1, sessionId)
            statement.setString(2, key.taskId)
            statement.setString(3, key.name)
            statement.executeQuery().use { rows ->
                if (rows.next()) Json.parseToJsonElement(rows.getString(1)).jsonObject else null
            }
        }
    }

    override suspend fun readDocument(sessionId: String, ref: DocumentRef): JsonObject? =
        exclusive { readDocumentRow(sessionId, ref) }

    private fun readDocumentRow(sessionId: String, ref: DocumentRef): JsonObject? {
        return connection.prepareStatement(
            "SELECT value_json FROM documents WHERE session_id = ? AND kind = ? AND scope = ? AND doc_id = ?"
        ).use { statement ->
            statement.setString(1, sessionId)
            statement.setString(2, ref.kind)
            statement.setString(3, ref.scope)
            statement.setString(4, ref.id)
            statement.executeQuery().use { rows ->
                if (rows.next()) Json.parseToJsonElement(rows.getString(1)).jsonObject else null
            }
        }
    }

    override suspend fun listReceipts(sessionId: String): List<DurableReceipt> = exclusive {
        connection.prepareStatement(
            "SELECT attempt_id, call_id, signature, intent_json, result_json FROM receipts WHERE session_id = ?"
        ).use { statement ->
            statement.setString(1, sessionId)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(
                            DurableReceipt(
                                rows.getString("attempt_id"), rows.getString("call_id"), rows.getString("signature"),
                                Json.parseToJsonElement(rows.getString("intent_json")).jsonObject,
                                rows.getString("result_json")?.let { Json.parseToJsonElement(it).jsonObject },
                            )
                        )
                    }
                }
            }
        }
    }

    override fun close() {
        closed = true
        connection.close()
    }

    private suspend fun <T> exclusive(block: () -> T): T = mutex.withLock {
        check(!closed && !connection.isClosed) { "Durable store is closed" }
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) { block() }
        }
    }

    private fun <T> transaction(block: () -> T): T {
        connection.autoCommit = false
        try {
            val value = block()
            connection.commit()
            return value
        } catch (failure: Throwable) {
            try {
                connection.rollback()
            } catch (_: Exception) {
            }
            throw failure
        } finally {
            connection.autoCommit = true
        }
    }

    private fun writable(lease: SessionLease): SessionRow {
        val session = checkNotNull(readSession(lease.sessionId, lock = true)) { "Session not found" }
        check(session.holds(lease.owner, lease.token, nowMillis())) { "Stale fencing token" }
        return session
    }

    private fun apply(lease: SessionLease, transaction: DurableTransaction) {
        val sessionId = lease.sessionId
        val known = if (transaction.entries.isNotEmpty() || transaction.selected) readEntryIds(sessionId) else mutableSetOf()
        var seq = if (transaction.entries.isEmpty()) 0L else readMaxSeq(sessionId)
        for (entry in transaction.entries) {
            val id = validateJournalEntry(sessionId, entry, known::contains)
            seq += 1
            connection.prepareStatement(
                "INSERT INTO journal(session_id, seq, entry_id, parent_id, payload) VALUES (?, ?, ?, ?, ?)"
            ).use { statement ->
                statement.setString(1, sessionId)
                statement.setLong(2, seq)
                statement.setString(3, id)
                statement.setString(4, entry.optionalParentId())
                statement.setString(5, entry.toString())
                statement.executeUpdate()
            }
            known.add(id)
        }
        for (mutation in transaction.receipts) applyReceipt(sessionId, mutation)
        if (transaction.selected) {
            val leaf = transaction.leafId
            require(leaf == null || leaf in known) { "Invalid session parent" }
            connection.prepareStatement(
                "UPDATE sessions SET leaf_id = ? WHERE session_id = ? AND fencing_token = ?"
            ).use { statement ->
                statement.setString(1, leaf)
                statement.setString(2, sessionId)
                statement.setLong(3, lease.token.value)
                check(statement.executeUpdate() == 1) { "Stale fencing token" }
            }
        }
        for (task in transaction.tasks) {
            connection.prepareStatement(
                """
                INSERT INTO tasks(session_id, task_id, kind, owner_task_id, background, replay, checkpoint_json, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (session_id, task_id) DO UPDATE SET
                  kind = excluded.kind, owner_task_id = excluded.owner_task_id, background = excluded.background,
                  replay = excluded.replay, checkpoint_json = excluded.checkpoint_json, status = excluded.status
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, sessionId)
                statement.setString(2, task.id)
                statement.setString(3, task.kind.name)
                statement.setString(4, task.ownerTaskId)
                statement.setBoolean(5, task.background)
                statement.setString(6, task.replay.name)
                statement.setString(7, task.storedCheckpoint().toString())
                statement.setString(8, task.status.name)
                statement.executeUpdate()
            }
        }
        for ((key, value) in transaction.memos) {
            connection.prepareStatement(
                "INSERT INTO memos(session_id, task_id, name, value_json) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING"
            ).use { statement ->
                statement.setString(1, sessionId)
                statement.setString(2, key.taskId)
                statement.setString(3, key.name)
                statement.setString(4, value.toString())
                statement.executeUpdate()
            }
        }
        for ((ref, value) in transaction.documents) {
            if (value == null) {
                connection.prepareStatement(
                    "DELETE FROM documents WHERE session_id = ? AND kind = ? AND scope = ? AND doc_id = ?"
                ).use { statement ->
                    statement.setString(1, sessionId)
                    statement.setString(2, ref.kind)
                    statement.setString(3, ref.scope)
                    statement.setString(4, ref.id)
                    statement.executeUpdate()
                }
            } else {
                connection.prepareStatement(
                    """
                    INSERT INTO documents(session_id, kind, scope, doc_id, value_json) VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT (session_id, kind, scope, doc_id) DO UPDATE SET value_json = excluded.value_json
                    """.trimIndent()
                ).use { statement ->
                    statement.setString(1, sessionId)
                    statement.setString(2, ref.kind)
                    statement.setString(3, ref.scope)
                    statement.setString(4, ref.id)
                    statement.setString(5, value.toString())
                    statement.executeUpdate()
                }
            }
        }
        for ((requestId, submission) in transaction.submissions) {
            connection.prepareStatement(
                """
                INSERT INTO submissions(session_id, request_id, payload_json) VALUES (?, ?, ?)
                ON CONFLICT (session_id, request_id) DO UPDATE SET payload_json = excluded.payload_json
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, sessionId)
                statement.setString(2, requestId)
                statement.setString(3, submission.toString())
                statement.executeUpdate()
            }
        }
        if (transaction.entries.isNotEmpty() || transaction.selected || transaction.receipts.isNotEmpty() ||
            transaction.tasks.isNotEmpty() || transaction.memos.isNotEmpty() ||
            transaction.documents.isNotEmpty() || transaction.submissions.isNotEmpty()
        ) {
            connection.prepareStatement(
                "UPDATE sessions SET seq = seq + 1 WHERE session_id = ? AND fencing_token = ?"
            ).use { statement ->
                statement.setString(1, sessionId)
                statement.setLong(2, lease.token.value)
                check(statement.executeUpdate() == 1) { "Stale fencing token" }
            }
        }
    }

    private fun applyReceipt(sessionId: String, mutation: ReceiptMutation) {
        when (mutation) {
            is ReceiptMutation.PutUnknown -> {
                val existing = readReceipt(sessionId, mutation.receipt.attemptId, mutation.receipt.callId)
                if (existing == null) {
                    connection.prepareStatement(
                        "INSERT INTO receipts(session_id, attempt_id, call_id, signature, intent_json) VALUES (?, ?, ?, ?, ?)"
                    ).use { statement ->
                        statement.setString(1, sessionId)
                        statement.setString(2, mutation.receipt.attemptId)
                        statement.setString(3, mutation.receipt.callId)
                        statement.setString(4, mutation.receipt.signature)
                        statement.setString(5, mutation.receipt.intent.toString())
                        statement.executeUpdate()
                    }
                } else {
                    require(existing.signature == mutation.receipt.signature) {
                        "Operation id was already used with different arguments or execution scope"
                    }
                }
            }
            is ReceiptMutation.Complete -> {
                connection.prepareStatement(
                    "UPDATE receipts SET result_json = ? WHERE session_id = ? AND attempt_id = ? AND call_id = ? AND signature = ? AND result_json IS NULL"
                ).use { statement ->
                    statement.setString(1, mutation.result.toString())
                    statement.setString(2, sessionId)
                    statement.setString(3, mutation.attemptId)
                    statement.setString(4, mutation.callId)
                    statement.setString(5, mutation.signature)
                    check(statement.executeUpdate() == 1) { "No matching outstanding operation" }
                }
            }
            is ReceiptMutation.Release -> {
                connection.prepareStatement(
                    "DELETE FROM receipts WHERE session_id = ? AND attempt_id = ? AND call_id = ? AND signature = ? AND result_json IS NULL"
                ).use { statement ->
                    statement.setString(1, sessionId)
                    statement.setString(2, mutation.attemptId)
                    statement.setString(3, mutation.callId)
                    statement.setString(4, mutation.signature)
                    check(statement.executeUpdate() == 1) { "No matching outstanding operation" }
                }
            }
        }
    }

    private fun readSession(sessionId: String, lock: Boolean): SessionRow? {
        val sql = if (lock) "SELECT * FROM sessions WHERE session_id = ? FOR UPDATE" else "SELECT * FROM sessions WHERE session_id = ?"
        return connection.prepareStatement(sql).use { statement ->
            statement.setString(1, sessionId)
            statement.executeQuery().use { rows -> if (rows.next()) rows.toSession() else null }
        }
    }

    private fun ResultSet.toSession() = SessionRow(
        sessionId = getString("session_id"),
        principal = getString("principal"),
        target = getString("target"),
        workspace = getString("workspace"),
        header = getString("header_json")?.let { Json.parseToJsonElement(it).jsonObject },
        leafId = getString("leaf_id"),
        fencingToken = getLong("fencing_token"),
        leaseOwner = getString("lease_owner"),
        leaseExpiresAt = getLong("lease_expires_at"),
        seq = getLong("seq"),
    )

    private fun ResultSet.toTask() = restoreTask(
        id = getString("task_id"),
        sessionId = getString("session_id"),
        kind = TaskKind.valueOf(getString("kind")),
        ownerTaskId = getString("owner_task_id"),
        background = getBoolean("background"),
        replay = ReplayPolicy.valueOf(getString("replay")),
        checkpoint = Json.parseToJsonElement(getString("checkpoint_json")).jsonObject,
        status = TaskStatus.valueOf(getString("status")),
    )

    private fun readEntries(sessionId: String): List<JsonObject> = readStoredEntries(sessionId).map { it.entry }

    private fun readStoredEntries(sessionId: String): List<StoredEntry> =
        connection.prepareStatement("SELECT seq, payload FROM journal WHERE session_id = ? ORDER BY seq").use { statement ->
            statement.setString(1, sessionId)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(StoredEntry(rows.getLong(1), Json.parseToJsonElement(rows.getString(2)).jsonObject))
                    }
                }
            }
        }

    private fun readEntryIds(sessionId: String): MutableSet<String> =
        connection.prepareStatement("SELECT entry_id FROM journal WHERE session_id = ?").use { statement ->
            statement.setString(1, sessionId)
            statement.executeQuery().use { rows ->
                mutableSetOf<String>().also { ids -> while (rows.next()) ids.add(rows.getString(1)) }
            }
        }

    private fun readMaxSeq(sessionId: String): Long =
        connection.prepareStatement("SELECT COALESCE(MAX(seq), 0) FROM journal WHERE session_id = ?").use { statement ->
            statement.setString(1, sessionId)
            statement.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else 0 }
        }

    private fun readReceipt(sessionId: String, attemptId: String, callId: String): DurableReceipt? =
        connection.prepareStatement(
            "SELECT signature, intent_json, result_json FROM receipts WHERE session_id = ? AND attempt_id = ? AND call_id = ?"
        ).use { statement ->
            statement.setString(1, sessionId)
            statement.setString(2, attemptId)
            statement.setString(3, callId)
            statement.executeQuery().use { rows ->
                if (!rows.next()) null
                else DurableReceipt(
                    attemptId, callId, rows.getString("signature"),
                    Json.parseToJsonElement(rows.getString("intent_json")).jsonObject,
                    rows.getString("result_json")?.let { Json.parseToJsonElement(it).jsonObject },
                )
            }
        }

    private fun readJson(sql: String, sessionId: String, requestId: String): JsonObject? =
        connection.prepareStatement(sql).use { statement ->
            statement.setString(1, sessionId)
            statement.setString(2, requestId)
            statement.executeQuery().use { rows ->
                if (rows.next()) Json.parseToJsonElement(rows.getString(1)).jsonObject else null
            }
        }
}
