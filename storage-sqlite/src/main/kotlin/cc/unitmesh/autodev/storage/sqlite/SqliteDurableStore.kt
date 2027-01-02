package cc.unitmesh.autodev.storage.sqlite

import cc.unitmesh.autodev.durable.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.sqlite.SQLiteConfig
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import kotlin.time.Clock

/**
 * SQLite DurableStore. One database holds binding, journal, selection, receipts, and leases.
 * Every write uses BEGIN IMMEDIATE and checks the caller's fencing token before mutating rows.
 */
class SqliteDurableStore private constructor(
    private val connection: Connection,
    private val nowMillis: () -> Long,
) : SessionInboxStore {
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
                val session = readSession(sessionId) ?: return@transaction false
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
                    """
                    UPDATE sessions SET lease_owner = NULL, lease_expires_at = 0
                    WHERE session_id = ? AND fencing_token = ? AND lease_owner = ?
                    """.trimIndent()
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
        fun open(path: Path, nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() }): SqliteDurableStore {
            path.parent?.let { Files.createDirectories(it) }
            Class.forName("org.sqlite.JDBC")
            val connection = DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}")
            try {
                connection.autoCommit = true
                connection.createStatement().use { statement ->
                    statement.execute("PRAGMA journal_mode=WAL")
                    statement.execute("PRAGMA foreign_keys=ON")
                    statement.execute("PRAGMA busy_timeout=5000")
                    statement.execute("PRAGMA synchronous=FULL")
                }
                restrictPermissions(path)
                return SqliteDurableStore(connection, nowMillis).also { it.migrate() }
            } catch (failure: Throwable) {
                try {
                    connection.close()
                } catch (_: Exception) {
                }
                throw failure
            }
        }

        /**
         * A single WAL snapshot, pinned on first read and released by close. Does not migrate, acquire
         * a lease or change the journal mode. SQLite may still manage its WAL/SHM sidecars.
         */
        fun openReadOnly(path: Path): SqliteDurableStore {
            require(Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                "Expected an existing database file: $path"
            }
            Class.forName("org.sqlite.JDBC")
            // Resolve system directory aliases (e.g. /var on macOS) and keep live WAL visibility.
            val config = SQLiteConfig().apply { setReadOnly(true) }
            val connection = DriverManager.getConnection("jdbc:sqlite:${path.toRealPath()}", config.toProperties())
            try {
                check(connection.isReadOnly) { "Driver did not honor read-only mode" }
                connection.createStatement().use { statement ->
                    statement.execute("PRAGMA query_only=ON")
                    statement.execute("BEGIN")
                }
                return SqliteDurableStore(connection) { Clock.System.now().toEpochMilliseconds() }
            } catch (failure: Throwable) {
                try { connection.close() } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        private fun restrictPermissions(path: Path) {
            if ("posix" !in path.fileSystem.supportedFileAttributeViews()) return
            val ownerOnly = java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")
            if (Files.exists(path)) Files.setPosixFilePermissions(path, ownerOnly)
            for (sidecar in listOf("${path}wal", "${path}shm", "${path}-wal", "${path}-shm")) {
                val extra = Path.of(sidecar)
                if (Files.exists(extra)) Files.setPosixFilePermissions(extra, ownerOnly)
            }
        }
    }

    private val mutex = Mutex()
    private var closed = false

    private fun requireWritable() {
        check(!connection.isReadOnly) { "Durable store is read-only" }
    }

    private fun migrate() {
        connection.createStatement().use { statement ->
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS sessions (
                  session_id TEXT PRIMARY KEY NOT NULL,
                  principal TEXT,
                  target TEXT,
                  workspace TEXT,
                  header_json TEXT,
                  leaf_id TEXT,
                  fencing_token INTEGER NOT NULL DEFAULT 0,
                  lease_owner TEXT,
                  lease_expires_at INTEGER NOT NULL DEFAULT 0,
                  seq INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent()
            )
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS journal (
                  session_id TEXT NOT NULL,
                  seq INTEGER NOT NULL,
                  entry_id TEXT NOT NULL,
                  parent_id TEXT,
                  payload TEXT NOT NULL,
                  PRIMARY KEY (session_id, entry_id),
                  UNIQUE (session_id, seq),
                  FOREIGN KEY (session_id) REFERENCES sessions(session_id)
                )
                """.trimIndent()
            )
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS receipts (
                  session_id TEXT NOT NULL,
                  attempt_id TEXT NOT NULL,
                  call_id TEXT NOT NULL,
                  signature TEXT NOT NULL,
                  intent_json TEXT NOT NULL,
                  result_json TEXT,
                  PRIMARY KEY (session_id, attempt_id, call_id),
                  FOREIGN KEY (session_id) REFERENCES sessions(session_id)
                )
                """.trimIndent()
            )
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS tasks (
                  session_id TEXT NOT NULL,
                  task_id TEXT NOT NULL,
                  kind TEXT NOT NULL,
                  owner_task_id TEXT,
                  background INTEGER NOT NULL,
                  replay TEXT NOT NULL,
                  checkpoint_json TEXT NOT NULL,
                  status TEXT NOT NULL,
                  PRIMARY KEY (session_id, task_id),
                  FOREIGN KEY (session_id) REFERENCES sessions(session_id)
                )
                """.trimIndent()
            )
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS memos (
                  session_id TEXT NOT NULL,
                  task_id TEXT NOT NULL,
                  name TEXT NOT NULL,
                  value_json TEXT NOT NULL,
                  PRIMARY KEY (session_id, task_id, name),
                  FOREIGN KEY (session_id) REFERENCES sessions(session_id)
                )
                """.trimIndent()
            )
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS documents (
                  session_id TEXT NOT NULL,
                  kind TEXT NOT NULL,
                  scope TEXT NOT NULL,
                  doc_id TEXT NOT NULL,
                  value_json TEXT NOT NULL,
                  PRIMARY KEY (session_id, kind, scope, doc_id),
                  FOREIGN KEY (session_id) REFERENCES sessions(session_id)
                )
                """.trimIndent()
            )
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS session_inbox (
                  position INTEGER PRIMARY KEY AUTOINCREMENT,
                  session_id TEXT NOT NULL REFERENCES sessions(session_id),
                  request_id TEXT NOT NULL,
                  input_json TEXT NOT NULL,
                  due_at BIGINT,
                  finished BOOLEAN NOT NULL DEFAULT FALSE,
                  UNIQUE(session_id, request_id)
                )
                """.trimIndent()
            )
            statement.execute("CREATE INDEX IF NOT EXISTS inbox_head ON session_inbox(session_id, position) WHERE NOT finished")
            statement.execute("CREATE INDEX IF NOT EXISTS inbox_due ON session_inbox(due_at, position) WHERE NOT finished AND due_at IS NOT NULL")
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS session_cancel (
                  session_id TEXT NOT NULL,
                  request_id TEXT NOT NULL,
                  requested_at INTEGER NOT NULL,
                  PRIMARY KEY (session_id, request_id),
                  FOREIGN KEY (session_id) REFERENCES sessions(session_id)
                )
                """.trimIndent()
            )
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS submissions (
                  session_id TEXT NOT NULL,
                  request_id TEXT NOT NULL,
                  payload_json TEXT NOT NULL,
                  PRIMARY KEY (session_id, request_id),
                  FOREIGN KEY (session_id) REFERENCES sessions(session_id)
                )
                """.trimIndent()
            )
        }
    }

    override suspend fun enqueue(binding: DurableBinding, requestId: String, input: JsonObject): InboxEntry = exclusive {
        require(requestId.isNotBlank())
        transaction {
            // Lock only for admission. The running host keeps its lease and its fencing token.
            val session = checkNotNull(readSession(binding.sessionId))
            require(session.binding() == binding) { "Session binding mismatch" }
            readInbox(binding.sessionId, requestId)?.let {
                if (it.input != input) throw InboxConflict()
                return@transaction it
            }
            connection.prepareStatement(
                "INSERT INTO session_inbox(session_id, request_id, input_json, due_at) VALUES (?, ?, ?, ?)"
            ).use { statement ->
                statement.setString(1, binding.sessionId)
                statement.setString(2, requestId)
                statement.setString(3, input.toString())
                statement.setLong(4, nowMillis())
                statement.executeUpdate()
            }
            connection.prepareStatement("UPDATE sessions SET seq = seq + 1 WHERE session_id = ?").use {
                it.setString(1, binding.sessionId)
                check(it.executeUpdate() == 1)
            }
            checkNotNull(readInbox(binding.sessionId, requestId))
        }
    }

    override suspend fun inboxEntry(sessionId: String, requestId: String): InboxEntry? =
        exclusive { readInbox(sessionId, requestId) }

    /** Read-only discovery for the single-owner SQLite server. Authorization is checked by the host. */
    suspend fun sessionIds(principal: String? = null): List<String> = exclusive {
        // An interrupted acquire can leave a lease-only row before bind. It has no session to discover.
        val where = if (principal == null) "WHERE principal IS NOT NULL OR header_json IS NOT NULL OR seq <> 0"
            else "WHERE principal = ?"
        connection.prepareStatement("SELECT session_id FROM sessions $where ORDER BY session_id").use {
            if (principal != null) it.setString(1, principal)
            it.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    /** The session directory needs only a handle, never a pending prompt. */
    suspend fun unfinishedHead(sessionId: String): String? = exclusive {
        connection.prepareStatement(
            "SELECT request_id FROM session_inbox WHERE session_id = ? AND NOT finished ORDER BY position LIMIT 1"
        ).use {
            it.setString(1, sessionId)
            it.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
    }

    /** The unfinished head (or last outcome when idle) and count behind it, from one read snapshot. */
    suspend fun inboxOverview(sessionId: String): Pair<String?, Int> = exclusive {
        connection.prepareStatement(
            """
            SELECT COALESCE(
              (SELECT request_id FROM session_inbox WHERE session_id = ? AND NOT finished ORDER BY position LIMIT 1),
              (SELECT request_id FROM session_inbox WHERE session_id = ? ORDER BY position DESC LIMIT 1)
            ), (SELECT COUNT(*) FROM session_inbox WHERE session_id = ? AND NOT finished)
            """.trimIndent()
        ).use {
            for (index in 1..3) it.setString(index, sessionId)
            it.executeQuery().use { rows ->
                check(rows.next())
                rows.getString(1) to (rows.getInt(2) - 1).coerceAtLeast(0)
            }
        }
    }

    private fun readInbox(sessionId: String, requestId: String? = null): InboxEntry? {
        val filter = if (requestId == null) "NOT finished ORDER BY position LIMIT 1" else "request_id = ?"
        return connection.prepareStatement("SELECT * FROM session_inbox WHERE session_id = ? AND $filter").use {
            it.setString(1, sessionId)
            if (requestId != null) it.setString(2, requestId)
            it.executeQuery().use { rows -> if (rows.next()) rows.toInboxEntry() else null }
        }
    }

    private fun ResultSet.toInboxEntry() = InboxEntry(
        getString("session_id"), getString("request_id"), getLong("position"),
        Json.parseToJsonElement(getString("input_json")).jsonObject,
        getLong("due_at").takeUnless { wasNull() }, getBoolean("finished"),
    )

    override suspend fun latestInboxPosition(): Long = exclusive {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COALESCE(MAX(position), 0) FROM session_inbox").use { rows ->
                check(rows.next())
                rows.getLong(1)
            }
        }
    }

    override suspend fun dueSessions(limit: Int, afterPosition: Long): List<InboxEntry> = exclusive {
        require(limit > 0 && afterPosition >= 0)
        val now = nowMillis()
        connection.prepareStatement(
            """
            SELECT i.* FROM session_inbox i JOIN sessions s ON i.session_id = s.session_id
            WHERE NOT i.finished AND i.due_at <= ? AND i.position > ?
              AND (s.lease_owner IS NULL OR s.lease_expires_at <= ?)
              AND NOT EXISTS (SELECT 1 FROM session_inbox earlier WHERE earlier.session_id = i.session_id
                              AND NOT earlier.finished AND earlier.position < i.position)
            ORDER BY i.position LIMIT ?
            """.trimIndent()
        ).use { statement ->
            statement.setLong(1, now)
            statement.setLong(2, afterPosition)
            statement.setLong(3, now)
            statement.setInt(4, limit)
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.toInboxEntry()) } }
        }
    }

    override suspend fun dueHead(lease: SessionLease): InboxEntry? = exclusive {
        transaction {
            writable(lease)
            readInbox(lease.sessionId)?.takeIf { (it.dueAtMillis ?: return@takeIf false) <= nowMillis() }
        }
    }

    override suspend fun signalCancel(sessionId: String, requestId: String): Unit = exclusive {
        require(sessionId.isNotBlank() && requestId.isNotBlank())
        transaction {
            checkNotNull(readSession(sessionId)) { "Session not found" }
            connection.prepareStatement(
                "INSERT OR IGNORE INTO session_cancel(session_id, request_id, requested_at) VALUES (?, ?, ?)"
            ).use { statement ->
                statement.setString(1, sessionId)
                statement.setString(2, requestId)
                statement.setLong(3, nowMillis())
                statement.executeUpdate()
            }
        }
    }

    override suspend fun isCancelSignaled(sessionId: String, requestId: String) = exclusive {
        connection.prepareStatement(
            "SELECT 1 FROM session_cancel WHERE session_id = ? AND request_id = ? LIMIT 1"
        ).use { statement ->
            statement.setString(1, sessionId)
            statement.setString(2, requestId)
            statement.executeQuery().use { rows -> rows.next() }
        }
    }

    override suspend fun acquire(sessionId: String, owner: String, ttlMillis: Long): SessionLease = exclusive {
        require(sessionId.isNotBlank() && owner.isNotBlank() && ttlMillis > 0)
        transaction {
            connection.prepareStatement(
                "INSERT OR IGNORE INTO sessions(session_id, fencing_token, lease_expires_at, seq) VALUES (?, 0, 0, 0)"
            ).use { statement ->
                statement.setString(1, sessionId)
                statement.executeUpdate()
            }
            val session = checkNotNull(readSession(sessionId))
            val now = nowMillis()
            val held = session.leaseOwner != null && session.leaseExpiresAt > now
            if (held && session.leaseOwner != owner) throw SessionLeaseHeldException()
            val token = session.fencingToken + 1
            val expiry = now + ttlMillis
            connection.prepareStatement(
                """
                UPDATE sessions SET fencing_token = ?, lease_owner = ?, lease_expires_at = ?
                WHERE session_id = ?
                """.trimIndent()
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
                    """
                    UPDATE sessions SET principal = ?, target = ?, workspace = ?, header_json = ?
                    WHERE session_id = ? AND fencing_token = ?
                    """.trimIndent()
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
                require(
                    session.binding() == binding && session.header == header
                ) { "Session belongs to a different principal or execution target" }
            }
        }
    }

    override suspend fun cursor(sessionId: String): SessionCursor? = exclusive {
        readTransaction {
            val session = readSession(sessionId) ?: return@readTransaction null
            if (session.principal == null || session.header == null) return@readTransaction null
            SessionCursor(session.seq, session.leafId, readMaxSeq(sessionId))
        }
    }

    override suspend fun load(sessionId: String): DurableSnapshot? = exclusive {
        readTransaction {
            val session = readSession(sessionId) ?: return@readTransaction null
            if (session.principal == null || session.header == null) return@readTransaction null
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
                        add(StoredEntry(rows.getLong("seq"), Json.parseToJsonElement(rows.getString("payload")).jsonObject))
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
            require(receipt.result == null) { "Unknown receipts cannot carry a result" }
            val existing = readReceipt(lease.sessionId, receipt.attemptId, receipt.callId)
            if (existing == null) {
                connection.prepareStatement(
                    """
                    INSERT INTO receipts(session_id, attempt_id, call_id, signature, intent_json, result_json)
                    VALUES (?, ?, ?, ?, ?, NULL)
                    """.trimIndent()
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
            val transaction = DurableTransaction(nowMillis())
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
        requireWritable()
        return begin("BEGIN IMMEDIATE", block)
    }

    private fun <T> readTransaction(block: () -> T): T =
        if (connection.isReadOnly) block() else begin("BEGIN", block)

    private fun <T> begin(statement: String, block: () -> T): T {
        connection.createStatement().use { it.execute(statement) }
        try {
            val value = block()
            connection.createStatement().use { it.execute("COMMIT") }
            return value
        } catch (failure: Throwable) {
            try {
                connection.createStatement().use { it.execute("ROLLBACK") }
            } catch (_: Exception) {
            }
            throw failure
        }
    }

    private fun writable(lease: SessionLease): SessionRow {
        val session = checkNotNull(readSession(lease.sessionId)) { "Session not found" }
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
            try {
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
            } catch (failure: Exception) {
                throw IllegalArgumentException("Duplicate session entry id", failure)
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
                ON CONFLICT(session_id, task_id) DO UPDATE SET
                  kind = excluded.kind, owner_task_id = excluded.owner_task_id, background = excluded.background,
                  replay = excluded.replay, checkpoint_json = excluded.checkpoint_json, status = excluded.status
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, sessionId)
                statement.setString(2, task.id)
                statement.setString(3, task.kind.name)
                statement.setString(4, task.ownerTaskId)
                statement.setInt(5, if (task.background) 1 else 0)
                statement.setString(6, task.replay.name)
                statement.setString(7, task.storedCheckpoint().toString())
                statement.setString(8, task.status.name)
                statement.executeUpdate()
            }
        }
        for ((key, value) in transaction.memos) {
            connection.prepareStatement(
                "INSERT OR IGNORE INTO memos(session_id, task_id, name, value_json) VALUES (?, ?, ?, ?)"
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
                    ON CONFLICT(session_id, kind, scope, doc_id) DO UPDATE SET value_json = excluded.value_json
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
                ON CONFLICT(session_id, request_id) DO UPDATE SET payload_json = excluded.payload_json
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, sessionId)
                statement.setString(2, requestId)
                statement.setString(3, submission.toString())
                statement.executeUpdate()
            }
        }
        transaction.inboxUpdate?.let { update ->
            check(readInbox(sessionId)?.position == update.position) { "Stale inbox head" }
            connection.prepareStatement(
                "UPDATE session_inbox SET due_at = ?, finished = ? WHERE session_id = ? AND position = ? AND NOT finished"
            ).use { statement ->
                statement.setObject(1, update.dueAtMillis)
                statement.setBoolean(2, update.finished)
                statement.setString(3, sessionId)
                statement.setLong(4, update.position)
                check(statement.executeUpdate() == 1) { "Stale inbox head" }
            }
        }
        if (transaction.inboxUpdate != null || transaction.entries.isNotEmpty() || transaction.selected ||
            transaction.receipts.isNotEmpty() ||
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

    override suspend fun findSubmission(sessionId: String, requestId: String): JsonObject? =
        exclusive { readSubmission(sessionId, requestId) }

    private fun readSubmission(sessionId: String, requestId: String): JsonObject? =
        connection.prepareStatement(
            "SELECT payload_json FROM submissions WHERE session_id = ? AND request_id = ?"
        ).use { statement ->
            statement.setString(1, sessionId)
            statement.setString(2, requestId)
            statement.executeQuery().use { rows ->
                if (rows.next()) Json.parseToJsonElement(rows.getString(1)).jsonObject else null
            }
        }

    override suspend fun requestIdForAttempt(sessionId: String, attemptId: String): String? = exclusive {
        connection.prepareStatement(
            "SELECT request_id FROM submissions WHERE session_id = ? AND json_extract(payload_json, '$.attemptId') = ? LIMIT 2"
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

    override suspend fun hasUnconfirmedReceipt(sessionId: String) = exclusive {
        connection.prepareStatement("SELECT 1 FROM receipts WHERE session_id = ? AND result_json IS NULL LIMIT 1").use {
            it.setString(1, sessionId)
            it.executeQuery().use { rows -> rows.next() }
        }
    }

    override suspend fun unconfirmedReceiptKeys(sessionId: String) = exclusive {
        connection.prepareStatement(
            "SELECT attempt_id, call_id FROM receipts WHERE session_id = ? AND result_json IS NULL"
        ).use { statement ->
            statement.setString(1, sessionId)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add("${rows.getString("attempt_id")}/${rows.getString("call_id")}")
                }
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

    private fun ResultSet.toTask() = restoreTask(
        id = getString("task_id"),
        sessionId = getString("session_id"),
        kind = TaskKind.valueOf(getString("kind")),
        ownerTaskId = getString("owner_task_id"),
        background = getInt("background") == 1,
        replay = ReplayPolicy.valueOf(getString("replay")),
        checkpoint = Json.parseToJsonElement(getString("checkpoint_json")).jsonObject,
        status = TaskStatus.valueOf(getString("status")),
    )

    private fun applyReceipt(sessionId: String, mutation: ReceiptMutation) {
        when (mutation) {
            is ReceiptMutation.PutUnknown -> {
                val existing = readReceipt(sessionId, mutation.receipt.attemptId, mutation.receipt.callId)
                if (existing == null) {
                    connection.prepareStatement(
                        """
                        INSERT INTO receipts(session_id, attempt_id, call_id, signature, intent_json, result_json)
                        VALUES (?, ?, ?, ?, ?, NULL)
                        """.trimIndent()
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
                val existing = checkNotNull(readReceipt(sessionId, mutation.attemptId, mutation.callId)) {
                    "No matching outstanding operation"
                }
                check(existing.signature == mutation.signature && existing.result == null) {
                    "No matching outstanding operation"
                }
                connection.prepareStatement(
                    """
                    UPDATE receipts SET result_json = ?
                    WHERE session_id = ? AND attempt_id = ? AND call_id = ? AND signature = ? AND result_json IS NULL
                    """.trimIndent()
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
                val existing = checkNotNull(readReceipt(sessionId, mutation.attemptId, mutation.callId)) {
                    "No matching outstanding operation"
                }
                check(existing.signature == mutation.signature && existing.result == null) {
                    "No matching outstanding operation"
                }
                connection.prepareStatement(
                    """
                    DELETE FROM receipts
                    WHERE session_id = ? AND attempt_id = ? AND call_id = ? AND signature = ? AND result_json IS NULL
                    """.trimIndent()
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

    private fun readSession(sessionId: String): SessionRow? =
        connection.prepareStatement("SELECT * FROM sessions WHERE session_id = ?").use { statement ->
            statement.setString(1, sessionId)
            statement.executeQuery().use { rows -> if (rows.next()) rows.toSession() else null }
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

    private fun readEntries(sessionId: String): List<JsonObject> = readStoredEntries(sessionId).map { it.entry }

    private fun readStoredEntries(sessionId: String): List<StoredEntry> =
        connection.prepareStatement("SELECT seq, payload FROM journal WHERE session_id = ? ORDER BY seq").use { statement ->
            statement.setString(1, sessionId)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(StoredEntry(rows.getLong("seq"), Json.parseToJsonElement(rows.getString("payload")).jsonObject))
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
}
