package lab

import cc.unitmesh.autodev.durable.DurableBinding
import cc.unitmesh.autodev.durable.ReplayPolicy
import cc.unitmesh.autodev.durable.SessionLeaseHeldException
import cc.unitmesh.autodev.durable.workflow.*
import cc.unitmesh.autodev.storage.postgres.PostgresDurableStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path

// Both JVMs see the same candidate. A barrier makes them race before the original writer expires.
fun main(args: Array<String>) = runBlocking {
    val name = args.single()
    val dir = Path.of(env("LAB_TRACE")).parent
    val id = "lease-race"
    val plan = WorkflowPlan("race", 1, listOf(Phase.Step("read", ReplayPolicy.SAFE)))
    val input = buildJsonObject { put("ref", "test") }
    suspend fun awaitFile(file: String) = withTimeout(15_000) {
        while (!Files.exists(dir.resolve(file))) delay(20)
    }
    PostgresDurableStore.open(jdbc() + "&password=" + env("PGPASSWORD")).use { store ->
        if (name == "seed") {
            val lease = store.acquire(id, "seed")
            store.bind(lease, DurableBinding("lab-owner", id, "lab-worker", "/logical-project"),
                buildJsonObject { put("type", "session"); put("id", id) })
            DurableWorkflow(store, lease, "r", plan).start(input)
            lease.release()
            return@use
        }
        require(name == "a" || name == "b")
        Files.createFile(dir.resolve(name))
        awaitFile(if (name == "a") "b" else "a")
        val first = try {
            store.acquire(id, name, 2_500)
        } catch (_: SessionLeaseHeldException) {
            null
        }
        if (first != null) {
            val run = DurableWorkflow(store, first, "r", plan)
            val late = checkNotNull(run.claim())
            check(late is Dispatch.Execute && late.state.attempt == 1)
            record("WINNER $name")
            // No heartbeat. Simulate the first executor waking up after a long pause.
            awaitFile("settled")
            val error = runCatching { run.complete(late, input) }.exceptionOrNull()
            check(error is IllegalStateException && error.message == "Stale fencing token")
            check(!first.renew())
            first.release()
            record("STALE_RESULT_REJECTED $name")
            Files.createFile(dir.resolve("fenced"))
        } else {
            record("LEASE_HELD $name")
            val next = withTimeout(12_000) {
                var lease: cc.unitmesh.autodev.durable.SessionLease? = null
                while (lease == null) {
                    try { lease = store.acquire(id, name, 15_000) }
                    catch (_: SessionLeaseHeldException) { delay(50) }
                }
                lease
            }
            val run = DurableWorkflow(store, next, "r", plan)
            val resumed = checkNotNull(run.claim())
            check(resumed is Dispatch.Execute && resumed.state.attempt == 2)
            check(run.complete(resumed, input).status == RunStatus.COMPLETED)
            record("TAKEOVER $name")
            Files.createFile(dir.resolve("settled"))
            awaitFile("fenced")
            check(next.renew() && run.claim() == null)
            check(run.snapshot()!!.status == RunStatus.COMPLETED)
            next.release()
            record("TERMINAL_STABLE $name")
        }
    }
}
