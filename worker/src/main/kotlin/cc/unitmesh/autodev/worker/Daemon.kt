package cc.unitmesh.autodev.worker

import cc.unitmesh.autodev.coding.tools.GrepQuery
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.durable.InvocationState
import cc.unitmesh.autodev.durable.InvocationStore
import cc.unitmesh.autodev.durable.MemoryInvocationStore
import cc.unitmesh.autodev.host.jvm.JvmFileOperations
import cc.unitmesh.autodev.host.jvm.JvmProcessOperations
import cc.unitmesh.autodev.host.jvm.JvmSearchOperations
import cc.unitmesh.autodev.ai.AbortSignal
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Path
import java.util.Base64

/** Outbound machine daemon. It dials the platform and never requires an inbound port. */
suspend fun runDaemon(
    baseUrl: String,
    token: String,
    workspace: Path,
    allowShell: Boolean,
    invocations: InvocationStore = MemoryInvocationStore(),
) {
    val endpoint = java.net.URI(baseUrl)
    val loopback = endpoint.host in setOf("127.0.0.1", "localhost", "[::1]")
    require(endpoint.scheme == "https" || (endpoint.scheme == "http" && loopback)) {
        "Machine credentials require HTTPS except on loopback"
    }
    val client = HttpClient(CIO)
    val files = JvmFileOperations(workspace)
    val search = JvmSearchOperations(workspace)
    val process = if (allowShell) JvmProcessOperations(workspace) else null
    val json = Json { ignoreUnknownKeys = true }
    val running = java.util.concurrent.ConcurrentHashMap<String, AbortSignal>()
    invocations.recoverInFlight(System.currentTimeMillis())
    try {
        var connected = false
        while (true) {
            try {
                if (!connected) {
                    client.post("$baseUrl/daemon/v1/connect") { header("Authorization", "Bearer $token") }
                    connected = true
                }
                val response = client.post("$baseUrl/daemon/v1/poll") { header("Authorization", "Bearer $token") }
                if (response.status == HttpStatusCode.NoContent) {
                    delay(500)
                    continue
                }
                val job = json.parseToJsonElement(response.bodyAsText()).jsonObject
                val result = coroutineScope {
                    val heartbeat = launch {
                        while (isActive) {
                            delay(10_000)
                            runCatching {
                                client.post("$baseUrl/daemon/v1/connect") { header("Authorization", "Bearer $token") }
                            }
                        }
                    }
                    val cancels = if (job.str("kind") == "process.run") launch {
                        while (isActive) {
                            delay(50)
                            try {
                                val response = client.post("$baseUrl/daemon/v1/cancel") { header("Authorization", "Bearer $token") }
                                if (response.status == HttpStatusCode.NoContent) continue
                                val cancelJob = json.parseToJsonElement(response.bodyAsText()).jsonObject
                                withContext(NonCancellable) {
                                    val cancelResult = executeDaemonJob(
                                        cancelJob.str("kind")!!, cancelJob["payload"]!!.jsonObject, files, search, process, running,
                                    )
                                    try {
                                        client.post("$baseUrl/daemon/v1/jobs/${cancelJob.str("id")}/result") {
                                            header("Authorization", "Bearer $token")
                                            contentType(ContentType.Application.Json)
                                            setBody(cancelResult.toString())
                                        }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        // Result post can retry on the next cancel poll if needed.
                                    }
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                // Keep listening while the current process job is still running.
                            }
                        }
                    } else null
                    try {
                        executeDaemonJob(
                            job.str("kind")!!, job["payload"]!!.jsonObject, files, search, process, running, invocations,
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        buildJsonObject { put("ok", false); put("error", failure.message ?: "daemon error") }
                    } finally {
                        heartbeat.cancel()
                        cancels?.cancel()
                    }
                }
                var submitted = false
                repeat(8) {
                    if (submitted) return@repeat
                    val posted = runCatching {
                        client.post("$baseUrl/daemon/v1/jobs/${job.str("id")}/result") {
                            header("Authorization", "Bearer $token")
                            contentType(ContentType.Application.Json)
                            setBody(result.toString())
                        }
                    }.getOrNull()
                    if (posted != null && posted.status.value in 200..299) submitted = true
                    else delay(250)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                connected = false
                delay(500)
            }
        }
    } finally {
        client.close()
    }
}

internal suspend fun executeDaemonJob(
    kind: String,
    payload: JsonObject,
    files: JvmFileOperations,
    search: JvmSearchOperations,
    process: JvmProcessOperations?,
    running: MutableMap<String, AbortSignal> = mutableMapOf(),
    invocations: InvocationStore = MemoryInvocationStore(),
): JsonObject {
    val callId = payload.str("callId") ?: "daemon"
    val invocationId = payload.str("invocationId")
        ?: payload.str("callId")?.takeIf { it.isNotBlank() && it != "daemon" }
        ?: java.util.UUID.randomUUID().toString()
    val context = OperationContext(callId, AbortSignal())
    if (kind == "process.cancel") {
        running[invocationId]?.abort()
        return buildJsonObject { put("ok", true) }
    }
    if (kind == "process.run") running[invocationId] = context.signal
    val sessionId = payload.str("sessionId")
    val agentId = payload.str("agentId")
    val summary = payload.str("command") ?: payload.str("path") ?: kind
    return invocations.record(invocationId, kind, summary, sessionId, agentId, callId) {
        val result = executeDaemonJobBody(kind, payload, files, search, process, running, invocationId, context)
        val ok = result["ok"]?.jsonPrimitive?.content != "false"
        result to Finish(
            when {
                kind == "process.run" && context.signal.aborted -> InvocationState.CANCELLED
                ok -> InvocationState.COMPLETED
                else -> InvocationState.FAILED
            },
            exitCode = result.str("exitCode")?.toIntOrNull(),
            outputSummary = result.str("output") ?: result.str("content"),
            error = result.str("error"),
        )
    }
}

private suspend fun executeDaemonJobBody(
    kind: String,
    payload: JsonObject,
    files: JvmFileOperations,
    search: JvmSearchOperations,
    process: JvmProcessOperations?,
    running: MutableMap<String, AbortSignal>,
    invocationId: String,
    context: OperationContext,
): JsonObject {
    return when (kind) {
        "files.read" -> buildJsonObject { put("ok", true); put("content", files.read(payload.str("path")!!, context)) }
        "files.readBytes" -> buildJsonObject { put("ok", true); put("content", Base64.getEncoder().encodeToString(files.readBytes(payload.str("path")!!, context))) }
        "files.write" -> {
            context.checkActive()
            files.write(payload.str("path")!!, payload.str("content").orEmpty(), payload.str("expected"), context)
            buildJsonObject { put("ok", true) }
        }
        "search.list" -> buildJsonObject {
            put("ok", true)
            put("entries", buildJsonArray {
                search.list(payload.str("path") ?: ".", context).forEach { entry ->
                    add(buildJsonObject { put("name", entry.name); put("isDirectory", entry.isDirectory) })
                }
            })
        }
        "search.find" -> buildJsonObject {
            put("ok", true)
            put("paths", buildJsonArray { search.find(payload.str("path") ?: ".", payload.str("pattern") ?: "*", payload.str("maxResults")?.toInt() ?: 100, context).forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        }
        "search.grep" -> buildJsonObject {
            put("ok", true)
            put("lines", buildJsonArray {
                search.grep(
                    payload.str("path") ?: ".",
                    GrepQuery(
                        payload.str("pattern") ?: "",
                        payload.str("glob"),
                        payload.str("ignoreCase") == "true" || payload["ignoreCase"]?.jsonPrimitive?.content == "true",
                        payload.str("literal") == "true" || payload["literal"]?.jsonPrimitive?.content == "true",
                        payload.str("contextLines")?.toIntOrNull() ?: 0,
                    ),
                    payload.str("maxResults")?.toInt() ?: 100,
                    context,
                ).forEach { line ->
                    add(buildJsonObject { put("path", line.path); put("lineNumber", line.lineNumber); put("text", line.text); put("isMatch", line.isMatch) })
                }
            })
        }
        "process.run" -> {
            val shell = process ?: throw IllegalStateException("Shell is disabled on this machine")
            val output = StringBuilder()
            try {
                val limit = 16_384
                val code = shell.run(payload.str("command")!!, payload.str("timeout")?.toDoubleOrNull(), context) { chunk ->
                    if (output.length < limit) output.append(chunk.take(limit - output.length))
                }
                buildJsonObject { put("ok", true); put("exitCode", code); put("output", output.toString()) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (context.signal.aborted) {
                    buildJsonObject { put("ok", false); put("error", failure.message ?: "Operation aborted") }
                } else {
                    throw failure
                }
            } finally {
                running.remove(invocationId)
            }
        }
        else -> buildJsonObject { put("ok", false); put("error", "Unknown job $kind") }
    }
}

private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content
