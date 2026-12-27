package cc.unitmesh.autodev.gateway

import cc.unitmesh.autodev.durable.DurableStore
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.sse.sse
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class AcquireRequest(val owner: String, val ttlMillis: Long = 30_000)

@Serializable
data class AcquireResponse(val sessionId: String, val owner: String, val token: Long)

fun Application.gateway(store: DurableStore) {
    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
    install(SSE)
    routing {
        get("/sessions/{id}") {
            val id = call.parameters["id"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            val snapshot = StoreConversationView(store, id).snapshot()
            call.respond("""{"seq":${snapshot.seq},"sessionId":"$id"}""")
        }
        post("/sessions/{id}/lease") {
            val id = call.parameters["id"] ?: return@post call.respond(HttpStatusCode.BadRequest)
            val owner = call.request.queryParameters["owner"]
                ?: runCatching { call.receive<AcquireRequest>().owner }.getOrNull()
                ?: return@post call.respond(HttpStatusCode.BadRequest, "owner required")
            val ttl = call.request.queryParameters["ttlMillis"]?.toLongOrNull() ?: 30_000
            try {
                val lease = store.acquire(id, owner, ttl)
                call.respond(
                    """{"sessionId":"${lease.sessionId}","owner":"${lease.owner}","token":${lease.token.value}}"""
                )
            } catch (failure: IllegalStateException) {
                call.respond(HttpStatusCode.Conflict, failure.message ?: "lease held")
            }
        }
        sse("/sessions/{id}/watch") {
            val id = call.parameters["id"] ?: return@sse
            val after = call.request.queryParameters["afterSeq"]?.toLongOrNull()
            StoreConversationView(store, id).watch(after).collect { delta ->
                send(delta.seq.toString())
            }
        }
    }
}
