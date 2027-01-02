package cc.unitmesh.autodev.gateway

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.durable.*
import cc.unitmesh.autodev.host.*
import cc.unitmesh.autodev.host.jvm.supervisor.*
import cc.unitmesh.autodev.storage.postgres.PostgresDurableStore
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.*

private val fixtureModel = Model("fixture", "local", "test")
private fun spec(id: String, budget: Int) = SessionSpec(id, "owner", "worker", "/workspace", "v1", "fixture", "read", maxAttempts = budget)
private fun database(backend: String): SessionInboxStore = if (backend == "pg") {
    PostgresDurableStore.open(System.getenv("AUTODEV_POSTGRES_URL"))
} else SqliteDurableStore.open(Path.of(backend))

object SupervisorCrashChild {
    @JvmStatic fun main(args: Array<String>): Unit = runBlocking {
        val (backend, id, window) = args
        database(backend).use { store ->
            val supervisor = SessionSupervisor(store, HostFactory { spec ->
                check(spec.sessionId == id)
                HostCapabilities(fixtureModel, ModelStream { _, _ ->
                    if (window == "model") Runtime.getRuntime().halt(72)
                    Message.assistant(fixtureModel, listOf(textBlock("answer")))
                }, emptyList(), Authorizer { Permission.Allow }, release = {
                    if (window == "commit") Runtime.getRuntime().halt(73)
                })
            }, ttlMillis = 700)
            supervisor.provision(spec(id, if (window == "model") 2 else 1))
            supervisor.submit(id, "owner", "r", "original")
            supervisor.drainOnce()
            error("Missed crash window")
        }
    }
}

class SupervisorCrashTest {
    @Test fun livePostgresRedeliversAfterModelAndHostCommitCrashes() = runBlocking {
        assumeTrue("Requires PostgreSQL", !System.getenv("AUTODEV_POSTGRES_URL").isNullOrBlank())
        checkRecovery("pg", "model")
        checkRecovery("pg", "commit")
    }

    @Test fun sqliteRedeliversAfterModelAndHostCommitCrashes() = runBlocking {
        val home = Files.createTempDirectory("supervisor-")
        try {
            for (window in listOf("model", "commit")) checkRecovery(home.resolve("$window.sqlite").toString(), window)
        } finally { home.toFile().deleteRecursively() }
    }

    private suspend fun checkRecovery(backend: String, window: String) {
        val id = "crash-${UUID.randomUUID()}"
        val child = ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-Xmx256m", "-cp", System.getProperty("java.class.path"), SupervisorCrashChild::class.java.name,
            backend, id, window).redirectErrorStream(true).start()
        try {
            assertTrue(child.waitFor(30, TimeUnit.SECONDS), "Child timeout")
            assertEquals(if (window == "model") 72 else 73, child.exitValue(), child.inputStream.bufferedReader().readText())
        } finally { child.destroyForcibly() }
        database(backend).use { store ->
            val original = checkNotNull(store.findSubmission(id, "r"))
            val attempt = original.string("attemptId")
            val pending = store.unfinishedTasks(id).singleOrNull { it.kind == TaskKind.MODEL_REQUEST }
            assertEquals(if (window == "model") "pending" else "completed", original.string("status"))
            assertEquals(window == "model", pending != null)
            var calls = 0
            val supervisor = SessionSupervisor(store, HostFactory { current ->
                assertEquals("model", window, "Archived results must not even open a model adapter")
                assertEquals(spec(id, 2), current)
                HostCapabilities(fixtureModel, ModelStream { _, _ ->
                    calls++
                    Message.assistant(fixtureModel, listOf(textBlock("answer")))
                }, emptyList(), Authorizer { Permission.Allow })
            })
            withTimeout(12_000) { while (supervisor.drainOnce() == 0) delay(50) }
            val view = checkNotNull(supervisor.status(id, "owner", "r"))
            assertEquals("COMPLETED", view.status)
            assertEquals(attempt, view.attemptId)
            assertEquals("answer", view.answer)
            assertEquals(if (window == "model") 1 else 0, calls)
            pending?.let {
                val recovered = checkNotNull(store.lookupTask(id, it.id))
                assertEquals(TaskStatus.COMPLETED, recovered.status)
                assertEquals(JsonPrimitive(2), recovered.checkpoint["attemptNo"])
            }
            val journal = store.readEntries(id)
            assertEquals(listOf("user", "assistant"), journal.mapNotNull { (it.entry["message"] as? JsonObject)?.string("role") })
            assertTrue(store.unfinishedTasks(id).isEmpty())
            assertEquals(view, supervisor.submit(id, "owner", "r", "original"))
            assertEquals(0, supervisor.drainOnce())
            assertEquals(journal, store.readEntries(id))
        }
    }
}
