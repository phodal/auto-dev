package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.coding.applyDrafts
import cc.unitmesh.autodev.durable.MemoryDurableStore
import cc.unitmesh.autodev.host.*
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DurableSessionTest {
    private val binding = ExecutionBinding("owner", "sess1", "local", "/workspace")

    private fun marker(value: String) = buildJsonObject {
        put("type", "custom_message")
        put("customType", "instruction")
        put("content", value)
        put("display", false)
    }

    @Test fun atomicDraftsAndReceiptsSurviveStoreReload() = runTest {
        val store = MemoryDurableStore { 1_000 }
        DurableSession.open(store, binding, owner = "writer-a").use { session ->
            session.manager.appendMessage(Message.user("question").fields)
            val committed = session.manager.applyDrafts(listOf(marker("one"), marker("two")))
            assertEquals(2, committed.size)
            val operation = Operation(
                binding, OperationKey(binding.sessionId, "attempt", "c1"), "edit", "1", Effect.WRITE,
                buildJsonObject { put("path", "note") },
            )
            assertEquals(Receipt.Missing, session.receipts.claim(operation))
            session.receipts.complete(operation, ToolResult.text("saved"))
        }
        DurableSession.open(store, binding, owner = "writer-b").use { session ->
            assertEquals(3, session.manager.entryCount)
            assertEquals("two", (session.manager.leafEntry!!["content"] as JsonPrimitive).content)
            val operation = Operation(
                binding, OperationKey(binding.sessionId, "attempt", "c1"), "edit", "1", Effect.WRITE,
                buildJsonObject { put("path", "note") },
            )
            assertIs<Receipt.Completed>(session.receipts.lookup(operation))
        }
        store.close()
    }

    @Test fun failedBatchCommitLeavesTheSessionUnchanged() {
        val store = MemoryDurableStore { 1_000 }
        DurableSession.open(store, binding, owner = "writer-a").use { session ->
            session.manager.appendMessage(Message.user("question").fields)
            assertFails {
                runBlocking {
                    session.store.commit(session.lease) {
                        appendEntry(buildJsonObject {
                            put("type", "custom")
                            put("id", "dup")
                            put("parentId", session.manager.leafId)
                            put("customType", "note")
                        })
                        appendEntry(buildJsonObject {
                            put("type", "custom")
                            put("id", "dup")
                            put("parentId", "dup")
                            put("customType", "note")
                        })
                    }
                }
            }
            assertEquals(1, session.manager.entryCount)
            assertEquals(1, runBlocking { store.load(binding.sessionId) }!!.entries.size)
        }
        store.close()
    }

    @Test fun staleLeaseCannotWriteAfterHandoff() = runTest {
        var now = 1_000L
        val store = MemoryDurableStore { now }
        val first = DurableSession.open(store, binding, owner = "writer-a", ttlMillis = 100)
        first.manager.appendMessage(Message.user("first").fields)
        now = 1_200
        DurableSession.open(store, binding, owner = "writer-b", ttlMillis = 100).use { second ->
            assertFails { first.manager.appendMessage(Message.user("stale").fields) }
            second.manager.appendMessage(Message.user("second").fields)
            assertEquals(2, second.manager.entryCount)
        }
        first.close()
        store.close()
    }

    @Test fun workingSetRestoreCanNavigateBackToASiblingBranch() = runTest {
        val store = MemoryDurableStore { 1_000 }
        val abandoned: String
        val sibling: String
        DurableSession.open(store, binding, owner = "writer-a").use { session ->
            val firstLeaf = session.manager.appendMessage(Message.user("first").fields)
            abandoned = session.manager.appendMessage(Message.user("second").fields)
            session.manager.branch(firstLeaf)
            sibling = session.manager.appendMessage(Message.user("sibling").fields)
        }
        DurableSession.open(store, binding, owner = "writer-b").use { session ->
            assertEquals(sibling, session.manager.leafId)
            assertTrue(session.manager.getEntries().none { it["id"]?.jsonPrimitive?.content == abandoned })
            assertEquals(2, session.manager.entryCount)
            session.manager.branch(abandoned)
            assertEquals(abandoned, session.manager.leafId)
        }
        store.close()
    }

    @Test fun concurrentClaimsReserveAnOperationOnlyOnce() = runTest {
        val store = MemoryDurableStore { 1_000 }
        DurableSession.open(store, binding, owner = "writer-a").use { session ->
            val operation = Operation(
                binding, OperationKey(binding.sessionId, "attempt", "c1"), "edit", "1", Effect.WRITE,
                buildJsonObject { put("path", "note") },
            )
            val claimed = coroutineScope {
                List(8) { async { session.receipts.claim(operation) } }.map { it.await() }
            }
            assertEquals(1, claimed.count { it == Receipt.Missing })
            assertEquals(7, claimed.count { it == Receipt.Unknown })
        }
        store.close()
    }
}
