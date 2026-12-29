package cc.unitmesh.autodev.worker

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.tools.GrepQuery
import cc.unitmesh.autodev.coding.tools.OperationContext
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class PathRequest(val path: String, val callId: String = "worker")

@Serializable
data class WriteRequest(
    val path: String,
    val content: String,
    val expectedContent: String? = null,
    val callId: String = "worker",
)

@Serializable
data class FindRequest(val path: String, val pattern: String, val maxResults: Int, val callId: String = "worker")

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
)

@Serializable
data class ProcessRequest(
    val command: String,
    val timeoutSeconds: Double? = null,
    val callId: String = "worker",
    val invocationId: String = callId,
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
fun Application.worker(workspace: Path, bearerToken: String? = null, allowShell: Boolean = false) {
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
    monitor.subscribe(ApplicationStopped) { running.values.forEach { it.abort() } }
    routing {
        get("/v1/health") { call.respond(HttpStatusCode.OK, "ready") }
        post("/v1/files/read") {
            val body = call.receive<PathRequest>()
            val content = files.read(body.path, OperationContext(body.callId, AbortSignal()))
            call.respond(TextResponse(content))
        }
        post("/v1/files/readBytes") {
            val body = call.receive<PathRequest>()
            val content = files.readBytes(body.path, OperationContext(body.callId, AbortSignal()))
            call.respond(BytesResponse(java.util.Base64.getEncoder().encodeToString(content)))
        }
        post("/v1/files/write") {
            val body = call.receive<WriteRequest>()
            files.write(body.path, body.content, body.expectedContent, OperationContext(body.callId, AbortSignal()))
            call.respond(HttpStatusCode.NoContent)
        }
        post("/v1/search/list") {
            val body = call.receive<PathRequest>()
            val entries = search.list(body.path, OperationContext(body.callId, AbortSignal()))
            call.respond(ListResponse(entries.map { ListEntry(it.name, it.isDirectory) }))
        }
        post("/v1/search/find") {
            val body = call.receive<FindRequest>()
            call.respond(PathsResponse(search.find(body.path, body.pattern, body.maxResults, OperationContext(body.callId, AbortSignal()))))
        }
        post("/v1/search/grep") {
            val body = call.receive<GrepRequest>()
            val query = GrepQuery(body.pattern, body.glob, body.ignoreCase, body.literal, body.contextLines)
            val lines = search.grep(body.path, query, body.maxResults, OperationContext(body.callId, AbortSignal()))
            call.respond(GrepResponse(lines.map { GrepHit(it.path, it.lineNumber, it.text, it.isMatch) }))
        }
        post("/v1/process/run") {
            if (!allowShell) return@post call.respond(HttpStatusCode.Forbidden)
            val body = call.receive<ProcessRequest>()
            val key = body.invocationId.ifBlank { body.callId }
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
                val code = process.run(body.command, body.timeoutSeconds, OperationContext(body.callId, signal)) {
                    output.append(it)
                }
                call.respond(ProcessResponse(code, output.text()))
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
