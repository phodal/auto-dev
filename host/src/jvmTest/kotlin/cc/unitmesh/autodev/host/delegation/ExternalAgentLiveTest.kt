package cc.unitmesh.autodev.host.delegation

import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

/** Opt-in. Only run against the isolated fixture created by external-agent-lab.py. */
class ExternalAgentLiveTest {
    @Test fun isolatedCodex() = runBlocking {
        val root = lab()
        val provider = LocalCodexProvider(
            BindingRef("local", "machine-project", "1"), Path.of(Files.readString(root.resolve("binary"))),
            root.resolve("project"), root.resolve("local"), root.resolve("receipts"), "gpt-5.4",
        )
        verifyDelivery(root, provider)
    }

    @Test fun isolatedT3() = runBlocking {
        val root = lab()
        val client = T3HttpClient(URI.create(Files.readString(root.resolve("url")))) {
            Files.readString(root.resolve("token"))
        }
        val projects = client.call("t3_project_list", buildJsonObject { put("limit", 100); put("cursor", 0) })
        val project = projects.getValue("projects").jsonArray.single().jsonObject.id("id")
        val capabilities = client.call("orchestrator_capabilities", JsonObject(emptyMap()))
        val codex = capabilities.getValue("providers").jsonArray.single { it.jsonObject.text("providerInstanceId") == "codex" }
        val fixtureModel = codex.jsonObject.getValue("models").jsonArray.first().jsonObject.id("id")
        Files.writeString(root.resolve("project-id"), project)
        Files.writeString(root.resolve("model"), fixtureModel)
        verifyDelivery(root, T3AgentProvider(BindingRef("t3", project, fixtureModel), client, "codex", fixtureModel))
    }

    private fun lab(): Path {
        val path = System.getenv("AUTODEV_ISOLATED_AGENT_LAB")
        assumeTrue("Requires external-agent-lab.py", !path.isNullOrBlank())
        return Path.of(path)
    }

    private suspend fun verifyDelivery(root: Path, provider: AgentProvider) {
        val origin = Origin("lab", "demo", "main")
        val registry = AgentProviderRegistry(listOf(provider)) { listOf(Grant(provider.binding, Action.entries.toSet())) }
        val database = root.resolve(provider.binding.instance + "-test.sqlite")
        val ref = SqliteDurableStore.open(database).use {
            val interrupted = object : AgentProvider by provider {
                override suspend fun submit(key: ExecutionRef, prompt: String): Observation {
                    provider.submit(key, prompt)
                    throw IOException("Dropped the native receipt")
                }
            }
            val initial = AgentProviderRegistry(listOf(interrupted)) { listOf(Grant(provider.binding, Action.entries.toSet())) }
            val service = DelegationService(it, initial)
            val target = service.discover(origin).single().binding
            val ref = service.submit(origin, target, "one", "Read-only protocol test")
            assertFailsWith<IOException> { service.drainOnce { _, failure -> throw failure } }
            assertEquals(State.UNCONFIRMED, service.status(origin, ref).state)
            ref
        }
        SqliteDurableStore.open(database).use {
            val service = DelegationService(it, registry)
            assertEquals(ref, service.submit(origin, provider.binding, "one", "Read-only protocol test"))
            withTimeout(45_000) {
                var view = service.status(origin, ref)
                while (!view.state.terminal) {
                    delay(500)
                    view = service.refresh(origin, ref)
                }
                assertEquals(State.COMPLETED, view.state)
                assertEquals("isolated response", service.result(origin, ref).answer)
            }
            val hold = Files.createFile(root.resolve("hold"))
            val started = root.resolve("started")
            try {
                val other = service.submit(origin, provider.binding, "two", "Test cancellation")
                service.refresh(origin, other)
                withTimeout(15_000) { while (!Files.exists(started)) delay(100) }
                var view = service.cancel(origin, other)
                withTimeout(15_000) {
                    while (!view.state.terminal) {
                        delay(300)
                        view = service.refresh(origin, other)
                    }
                }
                assertEquals(State.CANCELLED, view.state)
                assertEquals(Cancellation.CONFIRMED, view.cancellation)
                assertEquals(State.COMPLETED, service.status(origin, ref).state)
            } finally {
                Files.deleteIfExists(hold)
                Files.deleteIfExists(started)
            }
        }
    }
}
