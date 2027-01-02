package lab

import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.provider.ModelStreams
import cc.unitmesh.autodev.gateway.cloudGateway
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.Permission
import cc.unitmesh.autodev.host.jvm.supervisor.HostCapabilities
import cc.unitmesh.autodev.host.jvm.supervisor.HostFactory
import cc.unitmesh.autodev.host.jvm.supervisor.SessionSpec
import cc.unitmesh.autodev.host.jvm.supervisor.SessionSupervisor
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import io.ktor.http.HttpHeaders
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One pre-provisioned conversation. Clients can leave without cancelling the service job. */
fun main() = runBlocking {
    val token = env("LAB_BEARER").also { require(it.isNotBlank()) }
    val port = env("LAB_HTTP_PORT").toInt()
    val spec = SessionSpec("handoff", "lab-owner", "local", "/no-workspace", "v1", env("LAB_MODEL"),
        "no-tools", approvalTimeoutMillis = 15 * 60_000L)
    val model = localModel()
    val delegate = ModelStreams.builtIn().boundTo(model)
    val shutdown = CompletableDeferred<Unit>()
    val closed = CountDownLatch(1)
    try {
        SqliteDurableStore.open(Path.of(env("LAB_DB"))).use { store ->
            val service = SessionSupervisor(store, HostFactory { loaded ->
                check(loaded == spec)
                val stream = ModelStream { request, emit ->
                    record("MODEL_REQUEST")
                    delegate.stream(request, emit)
                }
                HostCapabilities(model, stream, emptyList(), Authorizer { Permission.Deny("No tools in handoff lab") },
                    options = buildJsonObject { put("temperature", 0.0); put("maxTokens", 512) })
            })
            service.provision(spec)
            val server = embeddedServer(CIO, host = "127.0.0.1", port = port) {
                cloudGateway(service) { call ->
                    spec.principal.takeIf { call.request.headers[HttpHeaders.Authorization] == "Bearer $token" }
                }
            }
            server.start(wait = false)
            val runner = launch(Dispatchers.Default) {
                service.run { _, failure -> System.err.println("Supervisor: ${failure.javaClass.simpleName}") }
            }
            Runtime.getRuntime().addShutdownHook(Thread {
                shutdown.complete(Unit)
                closed.await(10, TimeUnit.SECONDS)
            })
            try {
                println("http://127.0.0.1:$port/v1/sessions/${spec.sessionId}")
                shutdown.await()
            } finally {
                // Stop admission and wait for the delivery to release its lease before closing SQLite.
                server.stop(100, 2_000)
                runner.cancelAndJoin()
            }
        }
    } finally {
        closed.countDown()
    }
}
