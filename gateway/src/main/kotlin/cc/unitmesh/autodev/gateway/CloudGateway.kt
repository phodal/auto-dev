package cc.unitmesh.autodev.gateway

import cc.unitmesh.autodev.durable.InboxConflict
import cc.unitmesh.autodev.durable.SessionLeaseHeldException
import cc.unitmesh.autodev.durable.workflow.Decision
import cc.unitmesh.autodev.durable.workflow.Delivery
import cc.unitmesh.autodev.host.jvm.supervisor.SessionSupervisor
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.*
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.*
import io.ktor.server.sse.SSE
import io.ktor.util.AttributeKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class CloudInput(val requestId: String, val text: String)

private val principalKey = AttributeKey<String>("session-principal")

/** Install on a separate listener. The caller must authenticate each request, including SSE reconnects. */
fun Application.cloudGateway(
    supervisor: SessionSupervisor,
    sseQueueCapacity: Int = DEFAULT_SSE_QUEUE_CAPACITY,
    authenticate: suspend (ApplicationCall) -> String?,
) = installCloudRoutes(supervisor, authenticate, sseQueueCapacity = sseQueueCapacity)

internal fun Application.installCloudRoutes(
    supervisor: SessionSupervisor,
    authenticate: suspend (ApplicationCall) -> String?,
    personal: PersonalSessions? = null,
    sseQueueCapacity: Int = DEFAULT_SSE_QUEUE_CAPACITY,
) {
    install(ContentNegotiation) { json(Json { encodeDefaults = true }) }
    install(SSE)
    install(io.ktor.server.http.HttpRequestLifecycle) { cancelCallOnClose = true }
    val access = createRouteScopedPlugin("SessionAccess") {
        onCall { call ->
            val principal = authenticate(call)
            val id = call.parameters["id"]
            when {
                principal.isNullOrBlank() -> call.respond(HttpStatusCode.Unauthorized)
                id == null || !supervisor.owns(id, principal) -> call.respond(HttpStatusCode.NotFound)
                else -> call.attributes.put(principalKey, principal)
            }
        }
    }
    routing {
        if (personal != null) personalRoutes(personal)
        route("/v1/sessions/{id}") {
            install(access)
            if (personal != null) {
                get {
                    val id = checkNotNull(call.parameters["id"])
                    personal.conversation(id, call)
                }
            }
            post("/submissions") {
                val id = checkNotNull(call.parameters["id"])
                val body = if (personal == null) call.receive<CloudInput>()
                    else call.personalInput<CloudInput>(256 * 1024) ?: return@post
                if (personal != null && body.text.length > 32_000) return@post call.respond(HttpStatusCode.PayloadTooLarge)
                val result = try {
                    supervisor.submit(id, call.attributes[principalKey], body.requestId, body.text)
                } catch (_: InboxConflict) {
                    return@post call.respond(HttpStatusCode.Conflict)
                } catch (_: IllegalArgumentException) {
                    return@post call.respond(HttpStatusCode.BadRequest)
                } ?: return@post call.respond(HttpStatusCode.NotFound)
                call.response.header(HttpHeaders.Location, "/v1/sessions/$id/submissions/${body.requestId}")
                call.respond(HttpStatusCode.Accepted, result)
            }
            get("/submissions/{request}") {
                val view = supervisor.status(checkNotNull(call.parameters["id"]), call.attributes[principalKey],
                    checkNotNull(call.parameters["request"])) ?: return@get call.respond(HttpStatusCode.NotFound)
                call.respond(view)
            }
            post("/submissions/{request}/decision") {
                val decision = if (personal == null) call.receive<Decision>()
                    else call.personalInput<Decision>() ?: return@post
                val result = try {
                    supervisor.decide(checkNotNull(call.parameters["id"]), call.attributes[principalKey],
                        checkNotNull(call.parameters["request"]), decision)
                } catch (_: InboxConflict) {
                    return@post call.respond(HttpStatusCode.Conflict)
                } catch (_: SessionLeaseHeldException) {
                    return@post call.respond(HttpStatusCode.Conflict)
                } catch (_: IllegalArgumentException) {
                    return@post call.respond(HttpStatusCode.Conflict)
                }
                when (result) {
                    null -> call.respond(HttpStatusCode.NotFound)
                    Delivery.CLOSED -> call.respond(HttpStatusCode.Conflict)
                    Delivery.ACCEPTED, Delivery.DUPLICATE -> call.respond(HttpStatusCode.OK, result.name)
                }
            }
            watchSession(supervisor.store, sseQueueCapacity) { authenticate(it) == it.attributes[principalKey] }
        }
        // Preserve the original watch URL for reconnecting clients without exposing lease or takeover.
        route("/sessions/{id}") {
            install(access)
            watchSession(supervisor.store, sseQueueCapacity) { authenticate(it) == it.attributes[principalKey] }
        }
    }
}
