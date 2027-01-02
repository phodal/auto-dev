package lab

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.provider.ModelStreams
import cc.unitmesh.autodev.gateway.GatewaySessions
import cc.unitmesh.autodev.gateway.cloudGateway
import cc.unitmesh.autodev.gateway.gateway
import cc.unitmesh.autodev.host.*
import cc.unitmesh.autodev.host.jvm.supervisor.*
import cc.unitmesh.autodev.host.jvm.toolsFrom
import cc.unitmesh.autodev.storage.postgres.PostgresDurableStore
import cc.unitmesh.autodev.worker.RemoteExecutionEnv
import cc.unitmesh.autodev.worker.defaultWorkerClient
import io.ktor.client.request.post
import io.ktor.http.HttpHeaders
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path

private const val SESSION = "http-turn"
private const val REQUEST = "request-1"
internal fun configuration(id: String) = SessionSpec(id, "lab-owner", "lab-worker", "/logical-project",
    "fixture-v1", env("LAB_MODEL"), "fixture-only", maxAttempts = 2)

internal fun localModel() = Model(buildJsonObject {
    put("baseUrl", env("LAB_MODEL_URL").also { require(it.startsWith("http://127.0.0.1:")) })
    put("id", env("LAB_MODEL"))
    put("provider", "local")
    put("api", "openai-completions")
})

private fun serve() = runBlocking {
    PostgresDurableStore.open(jdbc() + "&password=" + env("PGPASSWORD")).use { store ->
        val service = SessionSupervisor(store, HostFactory { error("HTTP never executes a model") })
        service.provision(configuration(SESSION))
        embeddedServer(CIO, host = "127.0.0.1", port = env("LAB_HTTP_PORT").toInt()) {
            cloudGateway(service) { call ->
                "lab-owner".takeIf { call.request.headers[HttpHeaders.Authorization] == "Bearer ${env("LAB_BEARER")}" }
            }
        }.start(wait = true)
    }
}

private fun drain(first: Boolean) = runBlocking {
    PostgresDurableStore.open(jdbc() + "&password=" + env("PGPASSWORD")).use { store ->
        val service = SessionSupervisor(store, HostFactory { spec ->
            check(first && spec == configuration(SESSION))
            val http = defaultWorkerClient()
            val remote = RemoteExecutionEnv(spec.target, env("LAB_WORKER"), http, env("AUTODEV4_WORKER_TOKEN"))
            val model = localModel()
            val delegate = ModelStreams.builtIn().boundTo(model)
            val stream = ModelStream { request, emit ->
                val ready = Path.of(env("LAB_TRACE")).resolveSibling("continue")
                if (!Files.exists(ready)) {
                    record("PENDING_WITH_LEASE")
                    withTimeout(30_000) { while (!Files.exists(ready)) delay(20) }
                }
                record("MODEL_REQUEST")
                delegate.stream(request, emit)
            }
            HostCapabilities(model, stream, toolsFrom(remote, setOf(Effect.READ)).filter { it.tool.name == "read" },
                Authorizer { op ->
                    if (op.toolName == "read" && op.arguments["path"] == JsonPrimitive("$SESSION.txt")) Permission.Allow
                    else Permission.Deny("Only the assigned fixture is allowed")
                }, environment = remote, options = buildJsonObject { put("temperature", 0.0); put("maxTokens", 512) },
                release = {
                    http.close()
                    crash("host-commit-before-inbox-ack")
                })
        }, ttlMillis = 2_500)
        check(service.drainOnce() == 1 && !first)
        val view = checkNotNull(service.status(SESSION, "lab-owner", REQUEST))
        check(view.status == "COMPLETED" && env("LAB_MARKER") in checkNotNull(view.answer))
        check(service.drainOnce() == 0 && store.unfinishedTasks(SESSION).isEmpty())
        record("REDELIVERY_NO_EFFECT")
    }
}

// Reopen a real interrupted session in a separate JVM for every action. No injected task rows.
private fun originalTakeover() {
    val action = env("LAB_ACTION")
    Effects.session("gateway-orphan", create = action == "start") { opened, remote ->
        if (action != "check") {
            Effects.plan(opened, remote, "model")
            return@session
        }
        var calls = 0
        val host = ExecutionHost(opened.binding, opened.manager, Model(env("LAB_MODEL"), "local", "openai-completions"),
            ModelStream { _, _ -> calls++; error("Takeover must not call the model") },
            emptyList(), Authorizer { Permission.Deny("No tools during takeover") },
            receipts = opened.receipts, durable = DurableRuntime(opened.store, opened.lease))
        try {
            val sessions = GatewaySessions().apply { register(host) }
            testApplication {
                application { gateway(opened.store, sessions) }
                val id = opened.binding.sessionId
                val store = opened.store
                val journal = store.readEntries(id)
                val submission = checkNotNull(store.findSubmission(id, REQUEST))
                check(store.unfinishedTasks(id).isEmpty())
                val statuses = List(2) { client.post("/sessions/$id/takeover?owner=runner-b").status.value }
                check(store.readEntries(id) == journal && store.findSubmission(id, REQUEST) == submission)
                check(store.unfinishedTasks(id).isEmpty())
                check(calls == 0)
                record("TAKEOVER ${statuses.joinToString(" ")}")
            }
        } finally {
            host.close()
        }
    }
}

fun main(args: Array<String>) {
    when (args.single()) {
        "api" -> serve()
        "drain" -> drain(true)
        "redeliver" -> drain(false)
        "orphan" -> originalTakeover()
        else -> error("Unknown HTTP probe action")
    }
}
