package cc.unitmesh.autodev.platform

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

data class Record(
    val kind: String,
    val id: String,
    val orgId: String?,
    val projectId: String?,
    val data: JsonObject,
    val updatedAt: Long,
)

/** SQLite control-plane store. Secret values are stored encrypted by the caller. */
class PlatformStore private constructor(private val connection: Connection) : AutoCloseable {
    @Synchronized
    fun put(kind: String, id: String, data: JsonObject, orgId: String? = null, projectId: String? = null, now: Long = System.currentTimeMillis()) {
        connection.prepareStatement(
            """
            INSERT INTO records(kind, id, org_id, project_id, data, updated_at)
            VALUES(?,?,?,?,?,?)
            ON CONFLICT(kind, id) DO UPDATE SET org_id=excluded.org_id, project_id=excluded.project_id,
              data=excluded.data, updated_at=excluded.updated_at
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, kind)
            statement.setString(2, id)
            statement.setString(3, orgId)
            statement.setString(4, projectId)
            statement.setString(5, data.toString())
            statement.setLong(6, now)
            statement.executeUpdate()
        }
    }

    @Synchronized
    fun update(kind: String, id: String, transform: (Record) -> JsonObject?): Record? {
        val current = get(kind, id) ?: return null
        val next = transform(current) ?: return current
        put(kind, id, next, current.orgId, current.projectId)
        return get(kind, id)
    }

    /**
     * Compare-and-swap write. Succeeds only when the stored JSON still equals [expectedData].
     * A missing row is inserted only when [expectedData] is null.
     */
    @Synchronized
    fun casPut(
        kind: String,
        id: String,
        expectedData: String?,
        data: JsonObject,
        orgId: String? = null,
        projectId: String? = null,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        if (expectedData == null) {
            return connection.prepareStatement(
                """
                INSERT INTO records(kind, id, org_id, project_id, data, updated_at)
                VALUES(?,?,?,?,?,?)
                ON CONFLICT(kind, id) DO NOTHING
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, kind)
                statement.setString(2, id)
                statement.setString(3, orgId)
                statement.setString(4, projectId)
                statement.setString(5, data.toString())
                statement.setLong(6, now)
                statement.executeUpdate() == 1
            }
        }
        return connection.prepareStatement(
            """
            UPDATE records SET org_id=?, project_id=?, data=?, updated_at=?
            WHERE kind=? AND id=? AND data=?
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, orgId)
            statement.setString(2, projectId)
            statement.setString(3, data.toString())
            statement.setLong(4, now)
            statement.setString(5, kind)
            statement.setString(6, id)
            statement.setString(7, expectedData)
            statement.executeUpdate() == 1
        }
    }

    @Synchronized
    fun get(kind: String, id: String): Record? =
        connection.prepareStatement("SELECT kind, id, org_id, project_id, data, updated_at FROM records WHERE kind=? AND id=?").use { statement ->
            statement.setString(1, kind)
            statement.setString(2, id)
            statement.executeQuery().use { rows -> if (rows.next()) rows.record() else null }
        }

    @Synchronized
    fun delete(kind: String, id: String) {
        connection.prepareStatement("DELETE FROM records WHERE kind=? AND id=?").use { statement ->
            statement.setString(1, kind)
            statement.setString(2, id)
            statement.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM blobs WHERE kind=? AND id=?").use { statement ->
            statement.setString(1, kind)
            statement.setString(2, id)
            statement.executeUpdate()
        }
    }

    private val recordQueryCount = java.util.concurrent.atomic.AtomicLong()
    val recordQueries: Long get() = recordQueryCount.get()

    @Synchronized
    fun list(kind: String, orgId: String? = null, projectId: String? = null): List<Record> {
        recordQueryCount.incrementAndGet()
        val sql = buildString {
            append("SELECT kind, id, org_id, project_id, data, updated_at FROM records WHERE kind=?")
            if (orgId != null) append(" AND org_id=?")
            if (projectId != null) append(" AND project_id=?")
            append(" ORDER BY updated_at, id")
        }
        return connection.prepareStatement(sql).use { statement ->
            statement.setString(1, kind)
            var index = 2
            if (orgId != null) statement.setString(index++, orgId)
            if (projectId != null) statement.setString(index, projectId)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.record()) }
            }
        }
    }

    /** Incremental lookup by JSON fields so hot paths do not scan every record of a kind. */
    @Synchronized
    fun listWhere(
        kind: String,
        projectId: String? = null,
        equals: Map<String, String> = emptyMap(),
        states: Set<String>? = null,
    ): List<Record> {
        recordQueryCount.incrementAndGet()
        val sql = buildString {
            append("SELECT kind, id, org_id, project_id, data, updated_at FROM records WHERE kind=?")
            if (projectId != null) append(" AND project_id=?")
            equals.keys.forEach { field -> append(" AND json_extract(data, '$.$field')=?") }
            if (!states.isNullOrEmpty()) {
                append(" AND json_extract(data, '$.state') IN (${states.joinToString(",") { "?" }})")
            }
            append(" ORDER BY updated_at, id")
        }
        return connection.prepareStatement(sql).use { statement ->
            var index = 1
            statement.setString(index++, kind)
            if (projectId != null) statement.setString(index++, projectId)
            equals.values.forEach { value -> statement.setString(index++, value) }
            states?.forEach { state -> statement.setString(index++, state) }
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.record()) }
            }
        }
    }

    @Synchronized
    fun find(kind: String, predicate: (Record) -> Boolean): Record? = list(kind).firstOrNull(predicate)

    @Synchronized
    fun putBlob(kind: String, id: String, bytes: ByteArray, contentType: String) {
        connection.prepareStatement(
            """
            INSERT INTO blobs(kind, id, content_type, bytes) VALUES(?,?,?,?)
            ON CONFLICT(kind, id) DO UPDATE SET content_type=excluded.content_type, bytes=excluded.bytes
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, kind)
            statement.setString(2, id)
            statement.setString(3, contentType)
            statement.setBytes(4, bytes)
            statement.executeUpdate()
        }
    }

    @Synchronized
    fun getBlob(kind: String, id: String): Pair<String, ByteArray>? =
        connection.prepareStatement("SELECT content_type, bytes FROM blobs WHERE kind=? AND id=?").use { statement ->
            statement.setString(1, kind)
            statement.setString(2, id)
            statement.executeQuery().use { rows ->
                if (!rows.next()) null else rows.getString(1) to rows.getBytes(2)
            }
        }

    @Synchronized
    fun appendEvent(projectId: String, agentId: String, event: JsonObject, now: Long = System.currentTimeMillis()): Long {
        connection.prepareStatement(
            "INSERT INTO events(project_id, agent_id, payload, created_at) VALUES(?,?,?,?)",
            java.sql.Statement.RETURN_GENERATED_KEYS,
        ).use { statement ->
            statement.setString(1, projectId)
            statement.setString(2, agentId)
            statement.setString(3, event.toString())
            statement.setLong(4, now)
            statement.executeUpdate()
            statement.generatedKeys.use { keys ->
                check(keys.next())
                return keys.getLong(1)
            }
        }
    }

    private val eventQueryCount = java.util.concurrent.atomic.AtomicLong()
    val eventQueries: Long get() = eventQueryCount.get()

    @Synchronized
    fun events(agentId: String, after: Long = 0, limit: Int = 100): List<Pair<Long, JsonObject>> {
        eventQueryCount.incrementAndGet()
        return connection.prepareStatement(
            "SELECT seq, payload FROM events WHERE agent_id=? AND seq>? ORDER BY seq LIMIT ?"
        ).use { statement ->
            statement.setString(1, agentId)
            statement.setLong(2, after)
            statement.setInt(3, limit)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(rows.getLong(1) to platformJson.parseToJsonElement(rows.getString(2)).jsonObject)
                }
            }
        }
    }

    data class StoredEvent(
        val seq: Long,
        val projectId: String,
        val agentId: String,
        val createdAt: Long,
    )

    /**
     * Expired events that retention may delete. Idle, running, and waiting sessions
     * are excluded in SQL so a window of old live-session events cannot starve
     * cleanup of stopped sessions. Missing agent records remain eligible.
     */
    @Synchronized
    fun eventsOlderThan(cutoff: Long, limit: Int = 200): List<StoredEvent> =
        connection.prepareStatement(
            """
            SELECT e.seq, e.project_id, e.agent_id, e.created_at
            FROM events e
            LEFT JOIN records a ON a.kind='agent' AND a.id=e.agent_id
            WHERE e.created_at<?
              AND (a.id IS NULL OR json_extract(a.data, '$.state')='stopped')
            ORDER BY e.seq
            LIMIT ?
            """.trimIndent()
        ).use { statement ->
            statement.setLong(1, cutoff)
            statement.setInt(2, limit)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) {
                        add(StoredEvent(rows.getLong(1), rows.getString(2), rows.getString(3), rows.getLong(4)))
                    }
                }
            }
        }

    @Synchronized
    fun deleteEvent(seq: Long): Boolean =
        connection.prepareStatement("DELETE FROM events WHERE seq=?").use { statement ->
            statement.setLong(1, seq)
            statement.executeUpdate() == 1
        }

    override fun close() = connection.close()

    companion object {
        fun open(path: Path): PlatformStore {
            path.parent?.let { Files.createDirectories(it) }
            Class.forName("org.sqlite.JDBC")
            val connection = DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}")
            connection.autoCommit = true
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA journal_mode=WAL")
                statement.execute("PRAGMA foreign_keys=ON")
                statement.execute("PRAGMA busy_timeout=5000")
                statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS records(
                      kind TEXT NOT NULL,
                      id TEXT NOT NULL,
                      org_id TEXT,
                      project_id TEXT,
                      data TEXT NOT NULL,
                      updated_at INTEGER NOT NULL,
                      PRIMARY KEY(kind, id)
                    )
                    """.trimIndent()
                )
                statement.execute("CREATE INDEX IF NOT EXISTS records_org ON records(kind, org_id)")
                statement.execute("CREATE INDEX IF NOT EXISTS records_project ON records(kind, project_id)")
                statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS blobs(
                      kind TEXT NOT NULL,
                      id TEXT NOT NULL,
                      content_type TEXT NOT NULL,
                      bytes BLOB NOT NULL,
                      PRIMARY KEY(kind, id)
                    )
                    """.trimIndent()
                )
                statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS events(
                      seq INTEGER PRIMARY KEY AUTOINCREMENT,
                      project_id TEXT NOT NULL,
                      agent_id TEXT NOT NULL,
                      payload TEXT NOT NULL,
                      created_at INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                statement.execute("CREATE INDEX IF NOT EXISTS events_agent ON events(agent_id, seq)")
                statement.execute("CREATE INDEX IF NOT EXISTS events_created ON events(created_at)")
            }
            return PlatformStore(connection)
        }
    }
}

private fun ResultSet.record() = Record(
    kind = getString("kind"),
    id = getString("id"),
    orgId = getString("org_id"),
    projectId = getString("project_id"),
    data = platformJson.parseToJsonElement(getString("data")).jsonObject,
    updatedAt = getLong("updated_at"),
)
