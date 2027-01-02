package cc.unitmesh.autodev.worker

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.tools.GrepQuery
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.durable.InvocationState
import cc.unitmesh.autodev.durable.InvocationStore
import cc.unitmesh.autodev.durable.MemoryInvocationStore
import cc.unitmesh.autodev.host.jvm.JvmFileOperations
import cc.unitmesh.autodev.host.jvm.JvmProcessOperations
import cc.unitmesh.autodev.host.jvm.JvmSearchOperations
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.routing.get
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class PathRequest(
    val path: String,
    val callId: String = "worker",
    val invocationId: String? = null,
    val sessionId: String? = null,
    val agentId: String? = null,
)

@Serializable
data class WriteRequest(
    val path: String,
    val content: String,
    val expectedContent: String? = null,
    val callId: String = "worker",
    val invocationId: String? = null,
    val sessionId: String? = null,
    val agentId: String? = null,
)

@Serializable
data class FindRequest(
    val path: String,
    val pattern: String,
    val maxResults: Int,
    val callId: String = "worker",
    val invocationId: String? = null,
    val sessionId: String? = null,
    val agentId: String? = null,
)

@Serializable
data class GrepRequest(
    val path: String,
    val pattern: String,
    val glob: String? = null,
    val ignoreCase: Boolean = false,
    val literal: Boolean = false,
    val contextLines: Int = 0,
    val maxResults: Int,
    val callId: String = "worker",
    val invocationId: String? = null,
    val sessionId: String? = null,
    val agentId: String? = null,
)

@Serializable
data class ProcessRequest(
    val command: String,
    val timeoutSeconds: Double? = null,
    val callId: String = "worker",
    val invocationId: String = callId,
    val sessionId: String? = null,
    val agentId: String? = null,
)

@Serializable
data class CancelRequest(val callId: String, val invocationId: String = callId)

@Serializable
data class TextResponse(val content: String)

@Serializable
data class BytesResponse(val content: String)

@Serializable
data class ListResponse(val entries: List<ListEntry>)

@Serializable
data class ListEntry(val name: String, val isDirectory: Boolean)

@Serializable
data class PathsResponse(val paths: List<String>)

@Serializable
data class GrepResponse(val lines: List<GrepHit>)

@Serializable
data class GrepHit(val path: String, val lineNumber: Int, val text: String, val isMatch: Boolean)

@Serializable
data class ProcessResponse(val exitCode: Int?, val output: String)

/** Remote execution plane. Authorization and receipts stay on the control-plane host. */
fun Application.worker(
    workspace: Path,
    bearerToken: String? = null,
    allowShell: Boolean = false,
    invocations: InvocationStore = MemoryInvocationStore(),
) {
    require(bearerToken == null || (bearerToken.isNotBlank() && bearerToken.all { it.code in 33..126 })) {
        "Worker token must contain printable ASCII without whitespace"
    }
    if (bearerToken != null) intercept(ApplicationCallPipeline.Plugins) {
        val supplied = call.request.headers[HttpHeaders.Authorization]
        if (supplied != "Bearer $bearerToken") {
            call.respond(HttpStatusCode.Unauthorized)
            finish()
        }
    }
    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
    val files = JvmFileOperations(workspace)
    val search = JvmSearchOperations(workspace)
    val process = JvmProcessOperations(workspace)
    val running = ConcurrentHashMap<String, AbortSignal>()
    val cancelled = ConcurrentHashMap<String, Long>()
    val processLock = Any()
    runBlocking { invocations.recoverInFlight(System.currentTimeMillis()) }
    monitor.subscribe(ApplicationStopped) { running.values.forEach { it.abort() } }
    routing {
        get("/v1/health") { call.respond(HttpStatusCode.OK, "ready") }
        get("/v1/invocations/{invocationId}") {
            val id = call.parameters["invocationId"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            val row = invocations.get(id) ?: return@get call.respond(HttpStatusCode.NotFound)
            call.respond(row.view())
        }
        get("/v1/invocations") {
            val sessionId = call.request.queryParameters["sessionId"]
            val agentId = call.request.queryParameters["agentId"]
            val rows = when {
                !sessionId.isNullOrBlank() -> invocations.listBySession(sessionId)
                !agentId.isNullOrBlank() -> invocations.listByAgent(agentId)
                else -> return@get call.respond(HttpStatusCode.BadRequest, "sessionId or agentId is required")
            }
            call.respond(InvocationListResponse(rows.map { it.view() }))
        }
        post("/v1/files/read") {
            val body = call.receive<PathRequest>()
            val id = resolveInvocationId(body.invocationId, body.callId)
            val content = invocations.record(id, "files.read", body.path, body.sessionId, body.agentId, body.callId) {
                val text = files.read(body.path, OperationContext(body.callId, AbortSignal()))
                text to Finish(InvocationState.COMPLETED, outputSummary = text)
            }
            call.respond(TextResponse(content))
        }
        post("/v1/files/readBytes") {
            val body = call.receive<PathRequest>()
            val id = resolveInvocationId(body.invocationId, body.callId)
            val content = invocations.record(id, "files.readBytes", body.path, body.sessionId, body.agentId, body.callId) {
                val bytes = files.readBytes(body.path, OperationContext(body.callId, AbortSignal()))
                bytes to Finish(InvocationState.COMPLETED, outputSummary = "bytes=${bytes.size}")
            }
            call.respond(BytesResponse(java.util.Base64.getEncoder().encodeToString(content)))
        }
        post("/v1/files/write") {
            val body = call.receive<WriteRequest>()
            val id = resolveInvocationId(body.invocationId, body.callId)
            invocations.record(id, "files.write", "${body.path} bytes=${body.content.length}", body.sessionId, body.agentId, body.callId) {
                files.write(body.path, body.content, body.expectedContent, OperationContext(body.callId, AbortSignal()))
                Unit to Finish(InvocationState.COMPLETED, outputSummary = "wrote ${body.path}")
            }
            call.respond(HttpStatusCode.NoContent)
        }
        post("/v1/search/list") {
            val body = call.receive<PathRequest>()
            val id = resolveInvocationId(body.invocationId, body.callId)
            val entries = invocations.record(id, "search.list", body.path, body.sessionId, body.agentId, body.callId) {
                val listed = search.list(body.path, OperationContext(body.callId, AbortSignal()))
                listed to Finish(InvocationState.COMPLETED, outputSummary = "entries=${listed.size}")
            }
            call.respond(ListResponse(entries.map { ListEntry(it.name, it.isDirectory) }))
        }
        post("/v1/search/find") {
            val body = call.receive<FindRequest>()
            val id = resolveInvocationId(body.invocationId, body.callId)
            val paths = invocations.record(id, "search.find", "${body.path} ${body.pattern}", body.sessionId, body.agentId, body.callId) {
                val found = search.find(body.path, body.pattern, body.maxResults, OperationContext(body.callId, AbortSignal()))
                found to Finish(InvocationState.COMPLETED, outputSummary = "paths=${found.size}")
            }
            call.respond(PathsResponse(paths))
        }
        post("/v1/search/grep") {
            val body = call.receive<GrepRequest>()
            val id = resolveInvocationId(body.invocationId, body.callId)
            val query = GrepQuery(body.pattern, body.glob, body.ignoreCase, body.literal, body.contextLines)
            val lines = invocations.record(id, "search.grep", "${body.path} ${body.pattern}", body.sessionId, body.agentId, body.callId) {
                val hits = search.grep(body.path, query, body.maxResults, OperationContext(body.callId, AbortSignal()))
                hits to Finish(InvocationState.COMPLETED, outputSummary = "hits=${hits.size}")
            }
            call.respond(GrepResponse(lines.map { GrepHit(it.path, it.lineNumber, it.text, it.isMatch) }))
        }
        post("/v1/process/run") {
            if (!allowShell) return@post call.respond(HttpStatusCode.Forbidden)
            val body = call.receive<ProcessRequest>()
            val key = resolveInvocationId(body.invocationId.takeUnless { it == body.callId && it == "worker" }, body.callId)
            val signal = AbortSignal()
            val registered = synchronized(processLock) {
                purgeExpiredCancellations(cancelled)
                if (running.containsKey(key)) false else {
                    if (cancelled.remove(key) != null) signal.abort()
                    running[key] = signal
                    true
                }
            }
            if (!registered) return@post call.respond(HttpStatusCode.Conflict, "Invocation is already running")
            try {
                val output = BoundedProcessOutput()
                val recorded = invocations.record(key, "process.run", body.command, body.sessionId, body.agentId, body.callId) {
                    val code = process.run(body.command, body.timeoutSeconds, OperationContext(body.callId, signal)) {
                        output.append(it)
                    }
                    val text = output.text()
                    ProcessResponse(code, text) to Finish(
                        if (signal.aborted) InvocationState.CANCELLED else InvocationState.COMPLETED,
                        exitCode = code,
                        outputSummary = text,
                    )
                }
                call.respond(recorded)
            } finally {
                running.remove(key, signal)
                cancelled.remove(key)
            }
        }
        post("/v1/process/cancel") {
            val body = call.receive<CancelRequest>()
            val key = body.invocationId.ifBlank { body.callId }
            synchronized(processLock) {
                purgeExpiredCancellations(cancelled)
                val signal = running[key]
                if (signal != null) signal.abort()
                else cancelled[key] = System.currentTimeMillis() + CANCEL_RETENTION_MILLIS
            }
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

private const val CANCEL_RETENTION_MILLIS = 30_000L

private fun purgeExpiredCancellations(cancelled: ConcurrentHashMap<String, Long>) {
    val now = System.currentTimeMillis()
    cancelled.entries.removeIf { it.value <= now }
}

/** Keep remote process output within the same 1 MiB budget as local bash, retaining the tail. */
private class BoundedProcessOutput {
    private val buffer = StringBuilder()
    private var truncated = false

    fun append(chunk: String) {
        buffer.append(chunk)
        if (buffer.length <= MAX_OUTPUT_CHARS) return
        truncated = true
        var start = buffer.length - MAX_OUTPUT_CHARS
        if (start > 0 && start < buffer.length && buffer[start].isLowSurrogate()) start++
        buffer.delete(0, start)
    }

    fun text(): String = if (!truncated) buffer.toString() else "[output truncated]\n\n$buffer"

    private companion object {
        const val MAX_OUTPUT_CHARS = 1024 * 1024
    }
}
