package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class ReceiptClaimTest {
    private val model = Model("fixture", "local", "test")
    private val binding = ExecutionBinding("owner", "session", "laptop", "/workspace")
    private val allow = Authorizer { Permission.Allow }
    private val args = buildJsonObject { put("target", "same-path") }

    private fun operation(version: String = "1") = Operation(
        binding, OperationKey(binding.sessionId, "attempt", "call-1"), "change", version, Effect.WRITE, args
    )

    private fun call() = ToolCall("call-1", "change", args)

    private fun change(execute: suspend () -> ToolResult) = AgentTool(
        ToolDeclaration("change", "write", Json.parseToJsonElement(
            """{"type":"object","properties":{"target":{"type":"string"}},"required":["target"]}"""
        ).jsonObject),
        ExecutionMode.SEQUENTIAL
    ) { _, _, _, _ -> execute() }

    private suspend fun invoke(tool: AgentTool, signal: AbortSignal = AbortSignal()) = runToolCall(
        call(), Message.assistant(model, listOf(call().fields)), AgentContext(tools = listOf(tool)), signal = signal
    )

    private class ForwardingReceipts(
        private val inner: ReceiptStore,
        private val afterClaim: suspend (Operation, Receipt) -> Unit = { _, _ -> },
        private val onRelease: suspend (Operation) -> Unit = {}
    ) : ReceiptStore {
        override suspend fun lookup(operation: Operation) = inner.lookup(operation)
        override suspend fun claim(operation: Operation): Receipt {
            val previous = inner.claim(operation)
            afterClaim(operation, previous)
            return previous
        }
        override suspend fun complete(operation: Operation, result: ToolResult) = inner.complete(operation, result)
        override suspend fun release(operation: Operation) {
            onRelease(operation)
            inner.release(operation)
        }
    }

    @Test fun releaseDropsOnlyAMatchingUnknownIntent() = runTest {
        val store = MemoryReceiptStore()
        val op = operation()
        assertFailsWith<IllegalStateException> { store.release(op) }
        assertEquals(Receipt.Missing, store.claim(op))
        assertFailsWith<IllegalStateException> { store.release(op.copy(version = "2")) }
        assertEquals(Receipt.Unknown, store.lookup(op))
        store.release(op)
        assertEquals(Receipt.Missing, store.lookup(op))
        assertEquals(Receipt.Missing, store.claim(op))
        store.complete(op, ToolResult.text("ok"))
        assertFailsWith<IllegalStateException> { store.release(op) }
        assertEquals(Receipt.Completed(ToolResult.text("ok")), store.lookup(op))
    }

    @Test fun concurrentClaimsReserveAKeyOnce() = runTest {
        val store = MemoryReceiptStore()
        val op = operation()
        val results = List(8) { async { store.claim(op) } }.map { it.await() }
        assertEquals(1, results.count { it == Receipt.Missing })
        assertEquals(7, results.count { it == Receipt.Unknown })
        val released = List(4) { async { runCatching { store.release(op) } } }.map { it.await() }
        assertEquals(1, released.count { it.isSuccess })
        assertEquals(Receipt.Missing, store.lookup(op))
    }

    @Test fun abortAfterClaimBeforeExecuteLeavesTheKeyRetryable() = runTest {
        var runs = 0
        val store = MemoryReceiptStore()
        val signal = AbortSignal()
        val receipts = ForwardingReceipts(store, afterClaim = { _, previous ->
            if (previous == Receipt.Missing) signal.abort()
        })
        val tool = Registration(change { runs++; ToolResult.text("ok") }, Effect.WRITE, "1")
            .bind(binding, allow, receipts) { "attempt" }
        val aborted = invoke(tool, signal)
        assertEquals(0, runs)
        assertEquals("Operation aborted", aborted.message().text)
        assertEquals(Receipt.Missing, store.lookup(operation()))
        assertEquals("ok", invoke(tool).message().text)
        assertEquals(1, runs)
        assertIs<Receipt.Completed>(store.lookup(operation()))
    }

    @Test fun staleAttemptAfterClaimDoesNotExecuteOrKeepUnknown() = runTest {
        var runs = 0
        var attempt = "attempt"
        val store = MemoryReceiptStore()
        val receipts = ForwardingReceipts(store, afterClaim = { _, previous ->
            if (previous == Receipt.Missing) attempt = "next"
        })
        val tool = Registration(change { runs++; ToolResult.text("ok") }, Effect.WRITE, "1")
            .bind(binding, allow, receipts) { attempt }
        val aborted = invoke(tool)
        assertEquals(0, runs)
        assertEquals("Operation aborted", aborted.message().text)
        assertEquals(Receipt.Missing, store.lookup(operation()))
    }

    @Test fun failedReleaseAfterClaimKeepsUnknownAndRefusesRetry() = runTest {
        var runs = 0
        val store = MemoryReceiptStore()
        val signal = AbortSignal()
        val receipts = ForwardingReceipts(
            store,
            afterClaim = { _, previous -> if (previous == Receipt.Missing) signal.abort() },
            onRelease = { error("disk") }
        )
        val tool = Registration(change { runs++; ToolResult.text("ok") }, Effect.WRITE, "1")
            .bind(binding, allow, receipts) { "attempt" }
        assertEquals("Operation aborted", invoke(tool, signal).message().text)
        assertEquals(0, runs)
        assertEquals(Receipt.Unknown, store.lookup(operation()))
        assertContains(invoke(tool).message().text, "outcome unknown")
        assertEquals(0, runs)
    }

    @Test fun thrownExecuteKeepsUnknownAndRefusesReplay() = runTest {
        var runs = 0
        val store = MemoryReceiptStore()
        val tool = Registration(change { runs++; error("Lost connection") }, Effect.WRITE, "1")
            .bind(binding, allow, store) { "attempt" }
        assertContains(invoke(tool).message().text, "Lost connection")
        assertEquals(Receipt.Unknown, store.lookup(operation()))
        assertContains(invoke(tool).message().text, "outcome unknown")
        assertEquals(1, runs)
    }

    @Test fun abortAfterDispatchKeepsUnknown() = runTest {
        var runs = 0
        val store = MemoryReceiptStore()
        val tool = Registration(change {
            runs++
            error("Operation aborted")
        }, Effect.WRITE, "1").bind(binding, allow, store) { "attempt" }
        assertContains(invoke(tool).message().text, "Operation aborted")
        assertEquals(1, runs)
        assertEquals(Receipt.Unknown, store.lookup(operation()))
        assertContains(invoke(tool).message().text, "outcome unknown")
        assertEquals(1, runs)
    }
}
