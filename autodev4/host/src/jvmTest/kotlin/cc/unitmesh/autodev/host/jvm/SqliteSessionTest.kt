package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.coding.applyDrafts
import cc.unitmesh.autodev.durable.DurableStore
import cc.unitmesh.autodev.durable.DurableTransaction
import cc.unitmesh.autodev.durable.SessionLease
import cc.unitmesh.autodev.host.*
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SqliteSessionTest {
    private fun fixture(test: suspend (java.nio.file.Path, ExecutionBinding) -> Unit) = runTest {
        val root = Files.createTempDirectory("autodev-sqlite-host-").toRealPath()
        try {
            val workspace = Files.createDirectory(root.resolve("repo"))
            test(root.resolve("sessions"), ExecutionBinding("owner", "123", "local", workspace.toString()))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun sqliteBackendRestoresBranchSelectionAndReceipts() = fixture { home, binding ->
        val selected = openSqliteSession(home, binding, true).let { (store, session) ->
            session.use {
                val first = it.manager.appendMessage(Message.user("first").fields)
                it.manager.appendMessage(Message.user("old tip").fields)
                it.manager.branch(first)
                val operation = Operation(
                    binding, OperationKey(binding.sessionId, "a", "c"), "edit", "1", Effect.WRITE, buildJsonObject {},
                )
                assertEquals(Receipt.Missing, it.receipts.claim(operation))
                first
            }.also { store.close() }
        }
        openSqliteSession(home, binding, false).let { (store, session) ->
            session.use {
                assertEquals(selected, it.manager.leafId)
                val operation = Operation(
                    binding, OperationKey(binding.sessionId, "a", "c"), "edit", "1", Effect.WRITE, buildJsonObject {},
                )
                assertEquals(Receipt.Unknown, it.receipts.lookup(operation))
                it.receipts.complete(operation, ToolResult.text("confirmed"))
            }
            store.close()
        }
        openSqliteSession(home, binding, false).let { (store, session) ->
            session.use {
                val operation = Operation(
                    binding, OperationKey(binding.sessionId, "a", "c"), "edit", "1", Effect.WRITE, buildJsonObject {},
                )
                assertIs<Receipt.Completed>(it.receipts.lookup(operation))
            }
            store.close()
        }
    }

    @Test fun failedApplyDraftsLeavesNoPartialDraftsAfterRestart() = fixture { home, binding ->
        val database = home.resolve("autodev.sqlite")
        Files.createDirectories(home)
        val inner = SqliteDurableStore.open(database)
        val store = FailNextCommit(inner)
        DurableSession.open(store, binding, owner = "writer-a").use { session ->
            session.manager.appendMessage(Message.user("question").fields)
            val before = session.manager.entryCount
            store.fail = true
            assertFails {
                session.manager.applyDrafts(listOf(
                    buildJsonObject {
                        put("type", "custom_message")
                        put("customType", "instruction")
                        put("content", "one")
                        put("display", false)
                    },
                    buildJsonObject {
                        put("type", "custom_message")
                        put("customType", "instruction")
                        put("content", "two")
                        put("display", false)
                    },
                ))
            }
            assertEquals(before, session.manager.entryCount)
        }
        store.close()
        openSqliteSession(home, binding, false).let { (reopened, session) ->
            session.use {
                assertEquals(1, it.manager.entryCount)
                assertTrue(it.manager.getEntries().none { entry ->
                    entry.toString().contains("\"one\"") || entry.toString().contains("\"two\"")
                })
            }
            reopened.close()
        }
    }

    @Test fun applyDraftsRollsBackWhenTheSqliteCommitFails() = fixture { home, binding ->
        openSqliteSession(home, binding, true).let { (store, session) ->
            session.use {
                it.manager.appendMessage(Message.user("question").fields)
                it.manager.applyDrafts(listOf(buildJsonObject {
                    put("type", "custom_message")
                    put("customType", "instruction")
                    put("content", "kept")
                    put("display", false)
                }))
                assertEquals(2, it.manager.entryCount)
                assertFails {
                    it.store.commit(it.lease) {
                        appendEntry(it.manager.header)
                    }
                }
                assertEquals(2, it.manager.entryCount)
            }
            store.close()
        }
    }

    @Test fun sqliteHostPromptSurvivesRestart() = fixture { home, binding ->
        val workspace = java.nio.file.Path.of(binding.workspace)
        val model = Model("fixture", "local", "test")
        LocalCodingAgent.open(
            workspace, home, model,
            cc.unitmesh.autodev.ai.ModelStream { _, _ ->
                Message.assistant(model, listOf(cc.unitmesh.autodev.ai.textBlock("saved")))
            },
            sessionId = binding.sessionId, principal = binding.principal,
            storage = SessionStorage.SQLITE,
        ).use { agent ->
            assertEquals("saved", agent.prompt("hello").messages.last().text)
        }
        LocalCodingAgent.open(
            workspace, home, model,
            cc.unitmesh.autodev.ai.ModelStream { _, _ -> error("unused") },
            sessionId = binding.sessionId, principal = binding.principal,
            storage = SessionStorage.SQLITE, createIfMissing = false,
        ).use { agent ->
            assertEquals(binding.sessionId, agent.sessionId)
            assertTrue(agent.conversation().any { it.text.contains("saved") })
        }
    }

    @Test fun localCodingAgentCanOpenTheSqliteStore() = fixture { home, binding ->
        val workspace = java.nio.file.Path.of(binding.workspace)
        val model = Model("fixture", "local", "test")
        val stream = cc.unitmesh.autodev.ai.ModelStream { _, _ -> error("unused") }
        LocalCodingAgent.open(
            workspace, home, model, stream, sessionId = binding.sessionId, principal = binding.principal,
            storage = SessionStorage.SQLITE,
        ).use { agent ->
            assertEquals(binding.sessionId, agent.sessionId)
        }
        assertTrue(Files.isRegularFile(home.resolve("autodev.sqlite")))
        LocalCodingAgent.open(
            workspace, home, model, stream, sessionId = binding.sessionId, principal = binding.principal,
            storage = SessionStorage.SQLITE, createIfMissing = false,
        ).use { agent ->
            assertEquals(binding.sessionId, agent.sessionId)
        }
    }

    @Test fun importsAFileSessionIntoSqlite() = fixture { home, binding ->
        SessionDirectory.open(home, binding).use { directory ->
            val first = directory.manager.appendMessage(Message.user("first").fields)
            directory.manager.appendMessage(Message.user("tip").fields)
            directory.manager.branch(first)
            val operation = Operation(
                binding, OperationKey(binding.sessionId, "a", "c"), "edit", "1", Effect.WRITE, buildJsonObject {},
            )
            directory.receipts.claim(operation)
        }
        SqliteDurableStore.open(home.resolve("imported.sqlite")).use { store ->
            importFileSession(home, store, binding, "importer")
            val snapshot = kotlinx.coroutines.runBlocking { store.load(binding.sessionId) }!!
            assertEquals(2, snapshot.entries.size)
            assertEquals((snapshot.entries.first()["id"] as kotlinx.serialization.json.JsonPrimitive).content, snapshot.leafId)
        }
    }
}

private class FailNextCommit(private val inner: SqliteDurableStore) : DurableStore by inner {
    var fail = false
    override suspend fun <T> commit(lease: SessionLease, block: DurableTransaction.() -> T): T {
        if (fail) error("injected commit failure")
        return inner.commit(lease, block)
    }
    override fun close() = inner.close()
}
