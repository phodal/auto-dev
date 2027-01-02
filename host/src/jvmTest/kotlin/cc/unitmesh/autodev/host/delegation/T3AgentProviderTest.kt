package cc.unitmesh.autodev.host.delegation

import cc.unitmesh.autodev.durable.MemoryDurableStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.io.IOException
import kotlin.test.*

class T3AgentProviderTest {
    private val origin = Origin("user", "workspace", "chat")
    private val binding = BindingRef("t3", "P", "r1")
    private val store = MemoryDurableStore()
    private val calls = mutableListOf<Pair<String, JsonObject>>()
    private var loseLaunch = false
    private var project = "P"
    private var allowed = true
    private var revokeOnRead = false
    private var ambiguous = false
    private var truncated = false
    private var interruptLost = false
    private var latestRun = "R1"
    private var status = "running"

    private val peer = T3Client { name, args ->
        calls.add(name to args)
        if (name == "t3_thread_read" && revokeOnRead) allowed = false
        val response = when (name) {
            "t3_thread_launch" -> {
                if (loseLaunch) throw IOException("response lost after launch")
                """{"projectId":"P","threadId":"T","runId":"R1","status":"running"}"""
            }
            "t3_thread_list" -> """{"projectId":"P","threads":[{"projectId":"P","threadId":"T"}],
                "nextCursor":${if (ambiguous) 10 else "null"}}"""
            "t3_thread_wait" -> """{"threadId":"T","runId":"R1","status":"$status"}"""
            "t3_thread_interrupt" -> {
                if (interruptLost) throw IOException("interrupted")
                """{"threadId":"T","runId":"R1","status":"interrupt_requested"}"""
            }
            "t3_thread_read" -> """{
                "thread":{"threadId":"T","projectId":"$project","latestRunId":"$latestRun","pendingRequestCount":1},
                "recentRuns":[{"ordinal":2,"runId":"R2"},{"ordinal":1,"runId":"R1","status":"completed"}],
                "items":[
                  {"sourceThreadId":"T","runId":"R1","type":"assistant_message","visibility":"local",
                   "status":"completed","text":"original","textTruncated":$truncated},
                  {"sourceThreadId":"T","runId":"R2","type":"assistant_message","visibility":"local",
                   "status":"completed","text":"other turn"},
                  {"sourceThreadId":"T","runId":"R1","type":"assistant_message","visibility":"local",
                   "status":"completed","text":"child","subagentId":"agent"}
                ]}"""
            else -> error("Unexpected call")
        }
        Json.parseToJsonElement(response).jsonObject
    }

    private fun service() = DelegationService(store, AgentProviderRegistry(
        listOf(T3AgentProvider(binding, peer, "instance", "model")),
    ) { if (allowed) listOf(Grant(binding, Action.entries.toSet())) else emptyList() })

    @Test fun recoveryRequiresUniqueLaunchAndOriginalAnswer() = runBlocking<Unit> {
        loseLaunch = true
        val ref = service().submit(origin, binding, "request", "task")
        assertFailsWith<IOException> { service().refresh(origin, ref) }
        ambiguous = true
        assertEquals(State.UNCONFIRMED, service().refresh(origin, ref).state)
        ambiguous = false
        assertEquals(State.COMPLETED, service().refresh(origin, ref).state)
        assertEquals(1, calls.count { it.first == "t3_thread_launch" })
        assertEquals(ref.id, calls.first().second.text("clientRequestId"))
        assertEquals(ref.id, calls[1].second.text("clientRequestId"))
        truncated = true
        assertNull(service().result(origin, ref).answer)
        truncated = false
        assertEquals("original", service().result(origin, ref).answer)
    }

    @Test fun approvalAndCancellationBelongOnlyToTheOriginalRun() = runBlocking<Unit> {
        val ref = service().submit(origin, binding, "request", "task")
        service().refresh(origin, ref)
        assertEquals(State.WAITING_FOR_USER, service().refresh(origin, ref).state)
        latestRun = "R2"
        assertEquals(State.RUNNING, service().refresh(origin, ref).state)
        interruptLost = true
        assertFailsWith<IOException> { service().cancel(origin, ref) }
        assertEquals(Cancellation.PENDING, service().status(origin, ref).cancellation)
        status = "interrupted"
        assertEquals(Cancellation.CONFIRMED, service().cancel(origin, ref).cancellation)
        val args = calls.single { it.first == "t3_thread_interrupt" }.second
        assertEquals("T", args.text("threadId"))
        assertEquals("R1", args.text("runId"))
        assertEquals(JsonPrimitive(false), args["stop"])
    }

    @Test fun revocationDuringPreflightDoesNotSendOrClaimInterrupt() = runBlocking<Unit> {
        val ref = service().submit(origin, binding, "request", "task")
        service().refresh(origin, ref)
        revokeOnRead = true
        assertFailsWith<AccessDenied> { service().cancel(origin, ref) }
        assertTrue(calls.none { it.first == "t3_thread_interrupt" })
        allowed = true
        revokeOnRead = false
        assertEquals(Cancellation.NONE, service().status(origin, ref).cancellation)
        service().cancel(origin, ref)
        assertEquals(1, calls.count { it.first == "t3_thread_interrupt" })
    }

    @Test fun rejectsProjectChangeBeforeSendingInterrupt() = runBlocking<Unit> {
        val ref = service().submit(origin, binding, "request", "task")
        service().refresh(origin, ref)
        project = "another-project"
        assertFailsWith<InvalidReceipt> { service().cancel(origin, ref) }
        assertTrue(calls.none { it.first == "t3_thread_interrupt" })
    }
}
