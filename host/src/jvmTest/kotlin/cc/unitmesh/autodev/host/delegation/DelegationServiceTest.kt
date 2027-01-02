package cc.unitmesh.autodev.host.delegation

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.durable.InboxConflict
import cc.unitmesh.autodev.durable.MemoryDurableStore
import cc.unitmesh.autodev.host.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class DelegationServiceTest {
    private val origin = Origin("owner", "project", "main")
    private val binding = BindingRef("agent", "project", "v1")
    private val native = NativeRun("project", "run", "thread")
    private val store = MemoryDurableStore()
    private var grants = listOf(Grant(binding, Action.entries.toSet()))
    private val calls = AtomicInteger()
    private val cancels = AtomicInteger()
    private var loseReceipt = false
    private var observed = Observation(native, State.RUNNING)
    private var recovered: Observation? = observed
    private var answer: Answer? = Answer(native, "original")
    private var duringRead = {}

    private val provider = object : AgentProvider, ExactCancellation, SubmissionLookup, ResultReader {
        override val binding = this@DelegationServiceTest.binding
        override suspend fun submit(key: ExecutionRef, prompt: String): Observation {
            calls.incrementAndGet()
            if (loseReceipt) throw IOException("lost")
            return Observation(native, State.ACCEPTED)
        }
        override suspend fun observe(native: NativeRun) = observed
        override suspend fun lookup(key: ExecutionRef) = recovered
        override suspend fun result(native: NativeRun): Answer? {
            duringRead()
            return answer
        }
        override suspend fun cancel(native: NativeRun, beforeInterrupt: suspend () -> Unit): Observation {
            beforeInterrupt()
            cancels.incrementAndGet()
            return observed
        }
    }

    private fun service(driver: AgentProvider = provider) = DelegationService(
        store, AgentProviderRegistry(listOf(driver)) { grants },
    )
    private suspend fun enqueue() = service().submit(origin, binding, "key", "task")

    @Test fun schedulerObservesExistingRunAfterSubmitIsDisabled() = runBlocking<Unit> {
        val ref = enqueue()
        service().refresh(origin, ref)
        grants = listOf(Grant(binding, setOf(Action.OBSERVE, Action.RESULT)))
        observed = Observation(native, State.COMPLETED)
        val scheduler = launch { service().run { _, e -> throw e } }
        try {
            withTimeout(5000) {
                while (!service().status(origin, ref).state.terminal) delay(20)
            }
            assertEquals("original", service().result(origin, ref).answer)
            assertFailsWith<AccessDenied> { enqueue() }
            assertEquals(1, calls.get())
        } finally {
            scheduler.cancelAndJoin()
        }
    }

    @Test fun concurrentRetriesAcrossHostsDispatchOnceAndRejectChangedInput() = runBlocking<Unit> {
        val refs = List(12) { async(Dispatchers.Default) { enqueue() } }.awaitAll()
        val ref = refs.distinct().single()
        assertEquals(State.QUEUED, service().status(origin, ref).state)
        assertEquals(0, calls.get())
        List(4) { async(Dispatchers.Default) { service().drainOnce { _, e -> throw e } } }.awaitAll()
        assertEquals(1, calls.get())
        assertEquals(State.ACCEPTED, service().status(origin, ref).state)
        assertFailsWith<InboxConflict> { service().submit(origin, binding, "key", "different") }
        assertNotEquals(ref, service().submit(origin.copy(source = "second"), binding, "key", "task"))
        assertNotEquals(ref, service().submit(origin, binding, "new-key", "task"))
    }

    @Test fun lostReceiptAndLookupMissNeverAuthorizeResubmission() = runBlocking<Unit> {
        loseReceipt = true
        val ref = enqueue()
        assertFailsWith<IOException> { service().refresh(origin, ref) }
        recovered = null
        assertEquals(State.UNCONFIRMED, service().refresh(origin, enqueue()).state)
        assertTrue(store.dueSessions(10).isEmpty())
        recovered = Observation(native, State.COMPLETED)
        assertEquals(State.COMPLETED, service().refresh(origin, ref).state)
        assertEquals("original", service().result(origin, ref).answer)
        assertEquals(1, calls.get())
    }

    @Test fun changedOriginAndRevokedOrRotatedBindingsDoNotDispatch() = runBlocking<Unit> {
        val ref = enqueue()
        for (other in listOf(origin.copy(principal = "other"), origin.copy(workspace = "other"), origin.copy(source = "other"))) {
            assertFailsWith<AccessDenied> { service().status(other, ref) }
            assertFailsWith<AccessDenied> { service().cancel(other, ref) }
        }
        grants = emptyList()
        service().drainOnce { _, e -> assertIs<AccessDenied>(e) }
        grants = listOf(Grant(binding.copy(revision = "v2"), Action.entries.toSet()))
        assertFailsWith<AccessDenied> { service().refresh(origin, ref) }
        assertEquals(0, calls.get())
    }

    @Test fun rejectForeignRunAndPreventCachedResultLeak() = runBlocking<Unit> {
        val ref = enqueue()
        service().refresh(origin, ref)
        observed = Observation(native.copy(run = "other"), State.COMPLETED)
        assertFailsWith<InvalidReceipt> { service().refresh(origin, ref) }
        assertEquals(State.ACCEPTED, service().status(origin, ref).state)
        observed = Observation(native, State.COMPLETED)
        service().refresh(origin, ref)
        answer = Answer(native.copy(thread = "other"), "wrong")
        assertFailsWith<InvalidReceipt> { service().result(origin, ref) }
        answer = Answer(native, "right")
        val authorized = grants
        duringRead = { grants = emptyList() }
        assertFailsWith<AccessDenied> { service().result(origin, ref) }
        grants = authorized
        duringRead = {}
        assertEquals("right", service().result(origin, ref).answer)
        grants = listOf(Grant(binding, setOf(Action.OBSERVE)))
        assertNull(service().status(origin, ref).answer)
        assertFailsWith<AccessDenied> { service().result(origin, ref) }
    }

    @Test fun cancellationIsPreciseAndCompletionWinsTheRace() = runBlocking<Unit> {
        val ref = enqueue()
        service().refresh(origin, ref)
        assertEquals(Cancellation.PENDING, service().cancel(origin, ref).cancellation)
        observed = Observation(native, State.COMPLETED)
        val final = service().cancel(origin, ref)
        assertEquals(Cancellation.REJECTED, final.cancellation)
        assertEquals(State.COMPLETED, final.state)
        assertEquals(1, cancels.get())
        val queued = service().submit(origin, binding, "later", "task")
        assertEquals(State.CANCELLED, service().cancel(origin, queued).state)
        assertEquals(1, calls.get())
    }

    @Test fun unsupportedCapabilitiesAreNotAdvertisedOrInvoked() = runBlocking<Unit> {
        val basic = object : AgentProvider by provider {}
        val service = service(basic)
        assertEquals(setOf(Action.SUBMIT, Action.OBSERVE), service.discover(origin).single().actions)
        val ref = enqueue()
        assertFailsWith<AccessDenied> { service.cancel(origin, ref) }
        assertFailsWith<AccessDenied> { service.result(origin, ref) }
        assertEquals(0, cancels.get())
    }

    @Test fun hostAuthorizationGatesAdmissionAndToolReturnsBeforeDispatch() = runBlocking<Unit> {
        val host = ExecutionBinding(origin.principal, origin.source, "local", origin.workspace)
        val registration = service().registrations(host, "parent").single { it.tool.name == "delegate_agent" }
        val args = buildJsonObject { put("binding", Json.encodeToString(binding)); put("prompt", "task") }
        suspend fun invoke(permission: Permission) = registration.bind(
            host, Authorizer { permission }, MemoryReceiptStore(),
        ) { "attempt" }.execute("call", args, AbortSignal()) {}
        assertEquals(Effect.WRITE, registration.effect)
        assertFailsWith<cc.unitmesh.autodev.agent.ToolExecutionRefused> { invoke(Permission.Deny("no")) }
        assertTrue(store.dueSessions(10).isEmpty())
        val response = invoke(Permission.Allow)
        assertEquals(response, invoke(Permission.Allow))
        assertEquals(1, store.dueSessions(10).size)
        assertEquals(0, calls.get())
    }
}
