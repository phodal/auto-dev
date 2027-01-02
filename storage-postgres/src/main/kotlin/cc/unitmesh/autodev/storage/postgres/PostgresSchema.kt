package cc.unitmesh.autodev.storage.postgres

/** PostgreSQL DDL for DurableStore, leases, memos, documents, tasks, and submissions. */
object PostgresSchema {
    val statements: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS sessions (
          session_id TEXT PRIMARY KEY,
          principal TEXT,
          target TEXT,
          workspace TEXT,
          header_json TEXT,
          leaf_id TEXT,
          fencing_token BIGINT NOT NULL DEFAULT 0,
          lease_owner TEXT,
          lease_expires_at BIGINT NOT NULL DEFAULT 0,
          seq BIGINT NOT NULL DEFAULT 0
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS journal (
          session_id TEXT NOT NULL REFERENCES sessions(session_id),
          seq BIGINT NOT NULL,
          entry_id TEXT NOT NULL,
          parent_id TEXT,
          payload TEXT NOT NULL,
          PRIMARY KEY (session_id, entry_id),
          UNIQUE (session_id, seq)
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS receipts (
          session_id TEXT NOT NULL REFERENCES sessions(session_id),
          attempt_id TEXT NOT NULL,
          call_id TEXT NOT NULL,
          signature TEXT NOT NULL,
          intent_json TEXT NOT NULL,
          result_json TEXT,
          PRIMARY KEY (session_id, attempt_id, call_id)
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS tasks (
          session_id TEXT NOT NULL REFERENCES sessions(session_id),
          task_id TEXT NOT NULL,
          kind TEXT NOT NULL,
          owner_task_id TEXT,
          background BOOLEAN NOT NULL,
          replay TEXT NOT NULL,
          checkpoint_json TEXT NOT NULL,
          status TEXT NOT NULL,
          PRIMARY KEY (session_id, task_id)
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS memos (
          session_id TEXT NOT NULL REFERENCES sessions(session_id),
          task_id TEXT NOT NULL,
          name TEXT NOT NULL,
          value_json TEXT NOT NULL,
          PRIMARY KEY (session_id, task_id, name)
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS documents (
          session_id TEXT NOT NULL REFERENCES sessions(session_id),
          kind TEXT NOT NULL,
          scope TEXT NOT NULL,
          doc_id TEXT NOT NULL,
          value_json TEXT NOT NULL,
          PRIMARY KEY (session_id, kind, scope, doc_id)
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS submissions (
          session_id TEXT NOT NULL REFERENCES sessions(session_id),
          request_id TEXT NOT NULL,
          payload_json TEXT NOT NULL,
          PRIMARY KEY (session_id, request_id)
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS session_inbox (
          position BIGSERIAL PRIMARY KEY,
          session_id TEXT NOT NULL REFERENCES sessions(session_id),
          request_id TEXT NOT NULL,
          input_json TEXT NOT NULL,
          due_at BIGINT,
          finished BOOLEAN NOT NULL DEFAULT FALSE,
          UNIQUE(session_id, request_id)
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS inbox_head ON session_inbox(session_id, position) WHERE NOT finished",
        "CREATE INDEX IF NOT EXISTS inbox_due ON session_inbox(due_at, position) WHERE NOT finished AND due_at IS NOT NULL",
        """
        CREATE TABLE IF NOT EXISTS session_cancel (
          session_id TEXT NOT NULL REFERENCES sessions(session_id),
          request_id TEXT NOT NULL,
          requested_at BIGINT NOT NULL,
          PRIMARY KEY (session_id, request_id)
        )
        """.trimIndent(),
    )
}
