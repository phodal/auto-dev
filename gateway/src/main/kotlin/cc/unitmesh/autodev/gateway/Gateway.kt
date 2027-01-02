package cc.unitmesh.autodev.gateway

import cc.unitmesh.autodev.durable.DurableStore
import cc.unitmesh.autodev.durable.DurableTaskCoordinator
import cc.unitmesh.autodev.durable.StoreTaskRunner
import cc.unitmesh.autodev.host.Attempt
import cc.unitmesh.autodev.host.ExecutionHost
import cc.unitmesh.autodev.host.SubmissionConflict
import cc.unitmesh.autodev.host.isManagedSession
import io.ktor.sse.ServerSentEvent
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import io.ktor.server.sse.SSE
import io.ktor.server.sse.sse
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.takeWhile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class AcquireRequest(val owner: String, val ttlMillis: Long = 30_000)

@Serializable
data class AcquireResponse(val sessionId: String, val owner: String, val token: Long)

@Serializable
data class SubmitRequest(val text: String, val requestId: String? = null)

@Serializable
data class SteerRequest(val attemptId: String, val text: String)

@Serializable
data class SubmitResponse(val sessionId: String, val attemptId: String, val aborted: Boolean)

@Serializable
data class AttemptResponse(val sessionId: String, val attemptId: String?)

/** Live hosts registered with the gateway so multiple clients can submit, steer, and watch. */
class GatewaySessions {
    private val hosts = ConcurrentHashMap<String, ExecutionHost>()

    fun register(host: ExecutionHost) {
        hosts[host.binding.sessionId] = host
    }

    fun host(sessionId: String): ExecutionHost? = hosts[sessionId]
}

fun Application.gateway(
    store: DurableStore,
    sessions: GatewaySessions = GatewaySessions(),
    coordinatorFactory: (DurableStore) -> DurableTaskCoordinator = ::StoreTaskRunner,
    sseQueueCapacity: Int = DEFAULT_SSE_QUEUE_CAPACITY,
) {
    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
    install(SSE)
    routing {
        route("/sessions/{id}") {
            install(createRouteScopedPlugin("LocalSessionsOnly") {
                onCall { call ->
                    val id = call.parameters["id"] ?: return@onCall
                    if (store.isManagedSession(id)) call.respond(HttpStatusCode.NotFound)
                }
            })
            localSessions(store, sessions, coordinatorFactory)
            watchSession(store, sseQueueCapacity)
        }
    }
}

private fun Route.localSessions(
    store: DurableStore,
    sessions: GatewaySessions,
    coordinatorFactory: (DurableStore) -> DurableTaskCoordinator,
) {
    get("") {
        val id = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
        val snapshot = StoreConversationView(store, id).snapshot()
        call.respond(snapshot.view.toString())
    }
    get("/attempt") {
        val id = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
        val host = sessions.host(id) ?: return@get call.respond(HttpStatusCode.NotFound, "session is not hosted")
        call.respond(AttemptResponse(id, host.attempts.value?.id))
    }
    post("/lease") {
        val id = call.parameters["id"] ?: return@post call.respond(HttpStatusCode.BadRequest)
        val body = runCatching { call.receive<AcquireRequest>() }.getOrNull()
        val owner = call.request.queryParameters["owner"] ?: body?.owner
            ?: return@post call.respond(HttpStatusCode.BadRequest, "owner required")
        val ttl = call.request.queryParameters["ttlMillis"]?.toLongOrNull() ?: body?.ttlMillis ?: 30_000
        try {
            val lease = store.acquire(id, owner, ttl)
            call.respond(AcquireResponse(lease.sessionId, lease.owner, lease.token.value))
        } catch (failure: IllegalStateException) {
            call.respond(HttpStatusCode.Conflict, failure.message ?: "lease held")
        }
    }
    post("/submit") {
        val id = call.parameters["id"] ?: return@post call.respond(HttpStatusCode.BadRequest)
        val host = sessions.host(id) ?: return@post call.respond(HttpStatusCode.NotFound, "session is not hosted")
        val body = call.receive<SubmitRequest>()
        val result = try {
            host.prompt(body.text, body.requestId)
        } catch (conflict: SubmissionConflict) {
            return@post call.respond(HttpStatusCode.Conflict, conflict.message ?: "submission conflict")
        }
        call.respond(SubmitResponse(id, result.attempt.id, result.aborted))
    }
    post("/steer") {
        val id = call.parameters["id"] ?: return@post call.respond(HttpStatusCode.BadRequest)
        val host = sessions.host(id) ?: return@post call.respond(HttpStatusCode.NotFound, "session is not hosted")
        val body = call.receive<SteerRequest>()
        val accepted = host.steer(Attempt(id, body.attemptId), body.text)
        if (!accepted) call.respond(HttpStatusCode.Conflict, "attempt mismatch")
        else call.respond("""{"accepted":true}""")
    }
    post("/followUp") {
        val id = call.parameters["id"] ?: return@post call.respond(HttpStatusCode.BadRequest)
        val host = sessions.host(id) ?: return@post call.respond(HttpStatusCode.NotFound, "session is not hosted")
        val body = call.receive<SteerRequest>()
        val accepted = host.followUp(Attempt(id, body.attemptId), body.text)
        if (!accepted) call.respond(HttpStatusCode.Conflict, "attempt mismatch")
        else call.respond("""{"accepted":true}""")
    }
    post("/takeover") {
        val id = call.parameters["id"] ?: return@post call.respond(HttpStatusCode.BadRequest)
        val owner = call.request.queryParameters["owner"]
            ?: return@post call.respond(HttpStatusCode.BadRequest, "owner required")
        val hosted = sessions.host(id)
        if (hosted != null) {
            try {
                val resumed = hosted.resumeIfNeeded()
                call.respond(
                    SubmitResponse(
                        id,
                        resumed?.attempt?.id ?: hosted.attempts.value?.id.orEmpty(),
                        aborted = resumed?.aborted ?: false,
                    )
                )
            } catch (failure: IllegalStateException) {
                call.respond(HttpStatusCode.Conflict, failure.message ?: "takeover failed")
            }
            return@post
        }
        try {
            val lease = store.acquire(id, owner)
            try {
                coordinatorFactory(store).resumeUnfinished(lease)
                call.respond(AcquireResponse(lease.sessionId, lease.owner, lease.token.value))
            } finally {
                lease.release()
            }
        } catch (failure: IllegalStateException) {
            call.respond(HttpStatusCode.Conflict, failure.message ?: "lease held")
        }
    }
}

internal fun Route.watchSession(
    store: DurableStore,
    sseQueueCapacity: Int = DEFAULT_SSE_QUEUE_CAPACITY,
    authorized: suspend (ApplicationCall) -> Boolean = { true },
) {
    sse("/watch") {
        val id = call.parameters["id"] ?: return@sse
        val last = call.request.headers["Last-Event-ID"]
        val query = call.request.queryParameters
        val after = (
            if (last != null) last.substringBefore(':')
            else query["afterSeq"] ?: query["after_offset"]
        )?.toLongOrNull()
        val revision = (if (last != null) last.substringAfter(':', "") else query["afterRevision"])?.toLongOrNull()
        val view = StoreConversationView(store, id)
        val cursor = store.cursor(id)
        val invalid = after == null || after !in 0..(cursor?.journalSeq ?: 0) ||
            (revision != null && revision !in 0..(cursor?.seq ?: 0))
        val snapshot = if (invalid) view.snapshot() else null
        sendBounded(sseQueueCapacity) { offer ->
            if (snapshot != null) {
                if (!authorized(call)) return@sendBounded
                if (!offer(ServerSentEvent(data = snapshot.view.toString(), id = "${snapshot.seq}:${snapshot.revision}"))) {
                    throw SseQueueOverflow()
                }
            }
            view.watch(snapshot?.seq ?: after, snapshot?.revision ?: revision)
                .takeWhile { authorized(call) }.collect { delta ->
                    if (!offer(
                        ServerSentEvent(
                            data = """{"seq":${delta.seq},"revision":${delta.revision},"ops":${delta.ops}}""",
                            id = "${delta.seq}:${delta.revision}",
                        )
                    )) throw SseQueueOverflow()
                }
        }
    }
}
