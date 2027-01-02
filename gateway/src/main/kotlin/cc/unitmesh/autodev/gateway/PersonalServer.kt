package cc.unitmesh.autodev.gateway

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.coding.session.isValidSessionId
import cc.unitmesh.autodev.host.jvm.supervisor.HostFactory
import cc.unitmesh.autodev.host.jvm.supervisor.RequestSummary
import cc.unitmesh.autodev.host.jvm.supervisor.SessionSpec
import cc.unitmesh.autodev.host.jvm.supervisor.SessionSupervisor
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.nio.charset.CharacterCodingException
import java.security.SecureRandom
import java.util.Base64

/** A server restart revokes all devices. The local credential is never returned by HTTP. */
internal class Pairing(private val local: String, private val clock: () -> Long = System::currentTimeMillis) {
    private val random = SecureRandom()
    private val devices = mutableMapOf<String, Long>()
    private var code: String? = null
    private var deadline = 0L
    private var remaining = 0

    init { require(local.length >= 32) }

    fun isOwner(header: String?) = header == "Bearer $local"

    @Synchronized fun issue(): String {
        val alphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
        deadline = clock() + 120_000
        remaining = 5
        return (1..12).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
            .also { code = it }.chunked(4).joinToString("-")
    }

    @Synchronized fun redeem(value: String): String? {
        val now = clock()
        if (code == null || now >= deadline || remaining <= 0) return null
        remaining--
        if (value.trim().replace("-", "").uppercase() != code) return null
        code = null
        devices.entries.removeIf { it.value <= now }
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        devices["Bearer $token"] = now + 12 * 60 * 60_000L
        return token
    }

    @Synchronized fun valid(header: String?) = isOwner(header) || (devices[header] ?: Long.MIN_VALUE) > clock()
    @Synchronized fun logout(header: String?) { if (header != null) devices.remove(header) }
}

@Serializable private data class PairInput(val code: String)
@Serializable private data class CreateInput(val id: String)
@Serializable private data class SessionRow(val id: String, val revision: Long, val waiting: Boolean)
@Serializable private data class ChatLine(val role: String, val text: String)
@Serializable private data class Conversation(
    val id: String, val revision: Long, val messages: List<ChatLine>, val current: RequestSummary?, val queued: Int,
)

fun isPersonalSessionId(id: String): Boolean = id.length <= 64 && isValidSessionId(id)

internal class PersonalSessions(
    private val store: SqliteDurableStore, private val template: SessionSpec,
    factory: HostFactory, val pairing: Pairing,
) {
    val supervisor = SessionSupervisor(store, HostFactory { spec ->
        check(spec == template.copy(sessionId = spec.sessionId))
        factory.resolve(spec)
    })
    private val provisionLock = Mutex()
    val principal get() = template.principal

    suspend fun initialize() {
        // Validate every binding before the scheduler can claim any persisted work.
        for (id in store.sessionIds()) {
            if (supervisor.owns(id, principal)) create(id) else require(store.cursor(id)?.seq == 0L) {
                "Unexpected session in the personal store"
            }
        }
        create(template.sessionId)
    }

    suspend fun create(id: String) = provisionLock.withLock {
        require(isPersonalSessionId(id))
        supervisor.provision(template.copy(sessionId = id))
    }

    suspend fun list() = buildJsonObject {
        put("model", template.modelRef)
        put("readOnly", template.policyRef == "read-only")
        put("approval", template.approvalTimeoutMillis != null)
        put("sessions", buildJsonArray {
            for (id in store.sessionIds(principal)) {
                if (!supervisor.owns(id, principal)) continue
                val pending = store.unfinishedHead(id)
                val waiting = pending != null && supervisor.describe(id, principal, pending)?.status == "WAITING"
                add(Json.encodeToJsonElement(SessionRow(id, checkNotNull(store.cursor(id)).seq, waiting)))
            }
        })
    }

    suspend fun conversation(id: String, call: ApplicationCall) {
        // Use the earlier cursor as the validator. A racing commit always invalidates the next poll.
        val revision = checkNotNull(store.cursor(id)).seq
        val etag = "\"$id-$revision\""
        call.response.header(HttpHeaders.ETag, etag)
        if (call.request.headers[HttpHeaders.IfNoneMatch] == etag) return call.respond(HttpStatusCode.NotModified)
        val (requestId, queued) = store.inboxOverview(id)
        val current = requestId?.let { supervisor.describe(id, principal, it) }
        val entries = StoreConversationView(store, id).snapshot().view.getValue("entries").jsonArray
        val messages = entries.mapNotNull { entry ->
            val message = (entry.jsonObject["message"] as? JsonObject)?.let(::Message) ?: return@mapNotNull null
            if (message.role in setOf("user", "assistant") && message.text.isNotBlank()) ChatLine(message.role, message.text) else null
        }
        call.respond(Conversation(id, revision, messages, current, queued))
    }
}

internal fun Application.personalGateway(service: PersonalSessions) {
    install(createApplicationPlugin("PersonalResponseHeaders") {
        onCall { call ->
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.response.header("X-Content-Type-Options", "nosniff")
            call.response.header("Referrer-Policy", "no-referrer")
            call.response.header("Content-Security-Policy", "default-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'")
        }
    })
    installCloudRoutes(service.supervisor, { call ->
        service.principal.takeIf { service.pairing.valid(call.request.headers[HttpHeaders.Authorization]) }
    }, service)
}

/** Bound input before decoding, including requests with no Content-Length. */
internal suspend inline fun <reified T : Any> ApplicationCall.personalInput(limit: Long = 4096): T? {
    if (!request.contentType().match(ContentType.Application.Json)) {
        respond(HttpStatusCode.UnsupportedMediaType)
        return null
    }
    val bytes = receiveChannel().readBuffer(limit + 1).readByteArray()
    if (bytes.size > limit) {
        respond(HttpStatusCode.PayloadTooLarge)
        return null
    }
    return try {
        Json.decodeFromString<T>(bytes.decodeToString(throwOnInvalidSequence = true))
    } catch (_: CharacterCodingException) {
        respond(HttpStatusCode.BadRequest)
        null
    } catch (_: IllegalArgumentException) {
        respond(HttpStatusCode.BadRequest)
        null
    }
}

internal fun Route.personalRoutes(service: PersonalSessions) {
    val pairing = service.pairing
    val assets = mapOf("index.html" to ContentType.Text.Html, "app.css" to ContentType.Text.CSS,
        "app.js" to ContentType.Application.JavaScript, "app.webmanifest" to ContentType.parse("application/manifest+json"),
        "icon.svg" to ContentType.parse("image/svg+xml"))
    for ((name, type) in assets) {
        val bytes = checkNotNull(Pairing::class.java.getResourceAsStream("/remote/$name")).use { it.readBytes() }
        get(if (name == "index.html") "/" else "/$name") { call.respondBytes(bytes, type.withCharset(Charsets.UTF_8)) }
    }
    post("/v1/pair/code") {
        if (!pairing.isOwner(call.request.headers[HttpHeaders.Authorization])) return@post call.respond(HttpStatusCode.Unauthorized)
        call.respond(mapOf("code" to pairing.issue()))
    }
    post("/v1/pair") {
        val input = call.personalInput<PairInput>() ?: return@post
        val token = pairing.redeem(input.code) ?: return@post call.respond(HttpStatusCode.Unauthorized)
        call.respond(mapOf("token" to token))
    }
    post("/v1/logout") {
        pairing.logout(call.request.headers[HttpHeaders.Authorization])
        call.respond(HttpStatusCode.NoContent)
    }
    get("/v1/sessions") {
        if (!pairing.valid(call.request.headers[HttpHeaders.Authorization])) return@get call.respond(HttpStatusCode.Unauthorized)
        call.respond(service.list())
    }
    post("/v1/sessions") {
        if (!pairing.valid(call.request.headers[HttpHeaders.Authorization])) return@post call.respond(HttpStatusCode.Unauthorized)
        val id = call.personalInput<CreateInput>()?.id ?: return@post
        try {
            service.create(id)
        } catch (_: IllegalArgumentException) {
            return@post call.respond(HttpStatusCode.BadRequest)
        }
        call.respond(HttpStatusCode.OK, mapOf("id" to id))
    }
}

/** Bind only to loopback. Remote access uses an SSH tunnel or a trusted TLS terminator. */
suspend fun servePersonalSessions(
    store: SqliteDurableStore, spec: SessionSpec, factory: HostFactory, port: Int, ownerToken: String,
    stop: Deferred<Unit>, ready: suspend (Int) -> Unit, onFailure: (String?, Exception) -> Unit,
): Unit = coroutineScope {
    val service = PersonalSessions(store, spec, factory, Pairing(ownerToken))
    service.initialize()
    val server = embeddedServer(CIO, host = "127.0.0.1", port = port) { personalGateway(service) }
    server.start(wait = false)
    val runner = launch(Dispatchers.Default) { service.supervisor.run(onFailure = onFailure) }
    try {
        ready(server.engine.resolvedConnectors().single().port)
        stop.await()
    } finally {
        withContext(NonCancellable + Dispatchers.IO) {
            try { server.stop(100, 2_000) } finally { runner.cancelAndJoin() }
        }
    }
}
