package cc.unitmesh.autodev.storage.sqlite

import cc.unitmesh.autodev.durable.InvocationState
import cc.unitmesh.autodev.durable.InvocationStore
import cc.unitmesh.autodev.durable.WorkerInvocation
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/** SQLite invocation journal. Independent of session leases and fencing tokens. */
class SqliteInvocationStore private constructor(private val connection: Connection) : InvocationStore {
    override suspend fun start(invocation: WorkerInvocation) { synchronized(this) {
        require(invocation.state == InvocationState.RUNNING) { "New invocations must start as RUNNING" }
        connection.prepareStatement(
            """
            INSERT INTO invocations(
              invocation_id, session_id, agent_id, call_id, kind, state, input_summary,
              started_at, ended_at, exit_code, output_summary, error
            ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, invocation.invocationId)
            statement.setString(2, invocation.sessionId)
            statement.setString(3, invocation.agentId)
            statement.setString(4, invocation.callId)
            statement.setString(5, invocation.kind)
            statement.setString(6, invocation.state.name)
            statement.setString(7, invocation.inputSummary)
            statement.setLong(8, invocation.startedAtMillis)
            statement.setObject(9, invocation.endedAtMillis)
            statement.setObject(10, invocation.exitCode)
            statement.setString(11, invocation.outputSummary)
            statement.setString(12, invocation.error)
            statement.executeUpdate()
        }
    } }

    override suspend fun finish(
        invocationId: String,
        state: InvocationState,
        endedAtMillis: Long,
        exitCode: Int?,
        outputSummary: String?,
        error: String?,
    ) { synchronized(this) {
        require(state != InvocationState.RUNNING) { "Finished invocations cannot stay RUNNING" }
        connection.prepareStatement(
            """
            UPDATE invocations
            SET state=?, ended_at=?, exit_code=?, output_summary=?, error=?
            WHERE invocation_id=? AND state=?
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, state.name)
            statement.setLong(2, endedAtMillis)
            statement.setObject(3, exitCode)
            statement.setString(4, outputSummary)
            statement.setString(5, error)
            statement.setString(6, invocationId)
            statement.setString(7, InvocationState.RUNNING.name)
            statement.executeUpdate()
        }
    } }

    override suspend fun get(invocationId: String): WorkerInvocation? = synchronized(this) {
        connection.prepareStatement("SELECT * FROM invocations WHERE invocation_id=?").use { statement ->
            statement.setString(1, invocationId)
            statement.executeQuery().use { rows -> if (rows.next()) rows.invocation() else null }
        }
    }

    override suspend fun listBySession(sessionId: String): List<WorkerInvocation> = synchronized(this) {
        list("SELECT * FROM invocations WHERE session_id=? ORDER BY started_at, invocation_id", sessionId)
    }

    override suspend fun listByAgent(agentId: String): List<WorkerInvocation> = synchronized(this) {
        list("SELECT * FROM invocations WHERE agent_id=? ORDER BY started_at, invocation_id", agentId)
    }

    override suspend fun recoverInFlight(nowMillis: Long): Int = synchronized(this) {
        connection.prepareStatement(
            """
            UPDATE invocations
            SET state=?, ended_at=?, error=COALESCE(error, ?)
            WHERE state=?
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, InvocationState.UNKNOWN.name)
            statement.setLong(2, nowMillis)
            statement.setString(3, "Worker restarted while the invocation was in flight")
            statement.setString(4, InvocationState.RUNNING.name)
            statement.executeUpdate()
        }
    }

    fun finishedBefore(cutoffMillis: Long, limit: Int = 200): List<WorkerInvocation> = synchronized(this) {
        connection.prepareStatement(
            """
            SELECT * FROM invocations
            WHERE state<>? AND COALESCE(ended_at, started_at)<?
            ORDER BY started_at, invocation_id LIMIT ?
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, InvocationState.RUNNING.name)
            statement.setLong(2, cutoffMillis)
            statement.setInt(3, limit)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.invocation()) }
            }
        }
    }

    fun deleteFinished(invocationId: String): Boolean = synchronized(this) {
        connection.prepareStatement(
            "DELETE FROM invocations WHERE invocation_id=? AND state<>?"
        ).use { statement ->
            statement.setString(1, invocationId)
            statement.setString(2, InvocationState.RUNNING.name)
            statement.executeUpdate() == 1
        }
    }

    override fun close() = connection.close()

    private fun list(sql: String, key: String): List<WorkerInvocation> =
        connection.prepareStatement(sql).use { statement ->
            statement.setString(1, key)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.invocation()) }
            }
        }

    companion object {
        fun open(path: Path): SqliteInvocationStore {
            path.parent?.let { Files.createDirectories(it) }
            Class.forName("org.sqlite.JDBC")
            val connection = DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}")
            connection.autoCommit = true
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA journal_mode=WAL")
                statement.execute("PRAGMA busy_timeout=5000")
                statement.execute("PRAGMA synchronous=FULL")
                statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS invocations(
                      invocation_id TEXT PRIMARY KEY NOT NULL,
                      session_id TEXT,
                      agent_id TEXT,
                      call_id TEXT,
                      kind TEXT NOT NULL,
                      state TEXT NOT NULL,
                      input_summary TEXT NOT NULL,
                      started_at INTEGER NOT NULL,
                      ended_at INTEGER,
                      exit_code INTEGER,
                      output_summary TEXT,
                      error TEXT
                    )
                    """.trimIndent()
                )
                statement.execute("CREATE INDEX IF NOT EXISTS invocations_session ON invocations(session_id)")
                statement.execute("CREATE INDEX IF NOT EXISTS invocations_agent ON invocations(agent_id)")
            }
            return SqliteInvocationStore(connection)
        }
    }
}

private fun ResultSet.invocation() = WorkerInvocation(
    invocationId = getString("invocation_id"),
    sessionId = getString("session_id"),
    agentId = getString("agent_id"),
    callId = getString("call_id"),
    kind = getString("kind"),
    state = InvocationState.parse(getString("state")),
    inputSummary = getString("input_summary"),
    startedAtMillis = getLong("started_at"),
    endedAtMillis = getLong("ended_at").takeUnless { wasNull() },
    exitCode = getInt("exit_code").takeUnless { wasNull() },
    outputSummary = getString("output_summary"),
    error = getString("error"),
)
