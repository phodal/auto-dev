package cc.unitmesh.autodev.worker

import cc.unitmesh.autodev.coding.tools.DirectoryEntry
import cc.unitmesh.autodev.coding.tools.FileOperations
import cc.unitmesh.autodev.coding.tools.GrepLine
import cc.unitmesh.autodev.coding.tools.GrepQuery
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.coding.tools.ProcessOperations
import cc.unitmesh.autodev.coding.tools.SearchOperations
import cc.unitmesh.autodev.host.EnvironmentCapabilities
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionEnv
import cc.unitmesh.autodev.host.ExecutionEnvFactory
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.post
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.cancelAndJoin
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

class RemoteExecutionEnv(
    override val target: String,
    private val baseUrl: String,
    private val client: HttpClient = defaultWorkerClient(),
    bearerToken: String? = null,
    sessionId: String? = null,
    agentId: String? = null,
) : ExecutionEnv {
    override val files: FileOperations = RemoteFileOperations(baseUrl, client, bearerToken, sessionId, agentId)
    override val search: SearchOperations = RemoteSearchOperations(baseUrl, client, bearerToken, sessionId, agentId)
    override val process: ProcessOperations = RemoteProcessOperations(baseUrl, client, bearerToken, sessionId, agentId)
    override val capabilities: EnvironmentCapabilities = EnvironmentCapabilities.remote
}

class RemoteExecutionEnvFactory(
    private val endpoints: Map<String, String>,
    private val client: HttpClient = defaultWorkerClient(),
    private val bearerTokens: Map<String, String> = emptyMap(),
) : ExecutionEnvFactory {
    override suspend fun create(binding: ExecutionBinding): ExecutionEnv {
        val url = endpoints[binding.target]
            ?: throw IllegalStateException("Execution target ${binding.target} is offline or unavailable")
        try {
            client.post("$url/v1/search/list") {
                bearerTokens[binding.target]?.let { header(HttpHeaders.Authorization, "Bearer $it") }
                contentType(ContentType.Application.Json)
                setBody(PathRequest("."))
            }.requireSuccess()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            throw IllegalStateException("Execution target ${binding.target} is offline or unavailable", failure)
        }
        return RemoteExecutionEnv(binding.target, url, client, bearerTokens[binding.target], binding.sessionId, binding.sessionId)
    }
}

fun defaultWorkerClient() = HttpClient(CIO) {
    expectSuccess = true
    followRedirects = false
    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
}

private suspend fun HttpResponse.requireSuccess(): HttpResponse {
    if (!status.isSuccess()) error("Worker request failed: ${status.value} ${bodyAsText()}")
    return this
}

private suspend fun HttpClient.workerPost(
    bearerToken: String?, url: String, block: HttpRequestBuilder.() -> Unit,
): HttpResponse = post(url) {
    bearerToken?.let { header(HttpHeaders.Authorization, "Bearer $it") }
    block()
}

private class RemoteFileOperations(
    private val baseUrl: String,
    private val client: HttpClient,
    private val bearerToken: String?,
    private val sessionId: String?,
    private val agentId: String?,
) : FileOperations {
    override suspend fun read(path: String, context: OperationContext): String {
        context.checkActive()
        return client.workerPost(bearerToken, "$baseUrl/v1/files/read") {
            contentType(ContentType.Application.Json)
            setBody(PathRequest(path, context.callId, sessionId = sessionId, agentId = agentId))
        }.requireSuccess().body<TextResponse>().content
    }

    @OptIn(ExperimentalEncodingApi::class)
    override suspend fun readBytes(path: String, context: OperationContext): ByteArray {
        context.checkActive()
        val encoded = client.workerPost(bearerToken, "$baseUrl/v1/files/readBytes") {
            contentType(ContentType.Application.Json)
            setBody(PathRequest(path, context.callId, sessionId = sessionId, agentId = agentId))
        }.requireSuccess().body<BytesResponse>().content
        return Base64.decode(encoded)
    }

    override suspend fun write(path: String, content: String, expectedContent: String?, context: OperationContext) {
        context.checkActive()
        client.workerPost(bearerToken, "$baseUrl/v1/files/write") {
            contentType(ContentType.Application.Json)
            setBody(WriteRequest(path, content, expectedContent, context.callId, sessionId = sessionId, agentId = agentId))
        }.requireSuccess()
    }
}

private class RemoteSearchOperations(
    private val baseUrl: String,
    private val client: HttpClient,
    private val bearerToken: String?,
    private val sessionId: String?,
    private val agentId: String?,
) : SearchOperations {
    override suspend fun list(path: String, context: OperationContext): List<DirectoryEntry> {
        context.checkActive()
        return client.workerPost(bearerToken, "$baseUrl/v1/search/list") {
            contentType(ContentType.Application.Json)
            setBody(PathRequest(path, context.callId, sessionId = sessionId, agentId = agentId))
        }.requireSuccess().body<ListResponse>().entries.map { DirectoryEntry(it.name, it.isDirectory) }
    }

    override suspend fun find(path: String, pattern: String, maxResults: Int, context: OperationContext): List<String> {
        context.checkActive()
        return client.workerPost(bearerToken, "$baseUrl/v1/search/find") {
            contentType(ContentType.Application.Json)
            setBody(FindRequest(path, pattern, maxResults, context.callId, sessionId = sessionId, agentId = agentId))
        }.requireSuccess().body<PathsResponse>().paths
    }

    override suspend fun grep(path: String, query: GrepQuery, maxResults: Int, context: OperationContext): List<GrepLine> {
        context.checkActive()
        return client.workerPost(bearerToken, "$baseUrl/v1/search/grep") {
            contentType(ContentType.Application.Json)
            setBody(
                GrepRequest(
                    path, query.pattern, query.glob, query.ignoreCase, query.literal, query.contextLines,
                    maxResults, context.callId, sessionId = sessionId, agentId = agentId,
                )
            )
        }.requireSuccess().body<GrepResponse>().lines.map { GrepLine(it.path, it.lineNumber, it.text, it.isMatch) }
    }
}

private class RemoteProcessOperations(
    private val baseUrl: String,
    private val client: HttpClient,
    private val bearerToken: String?,
    private val sessionId: String?,
    private val agentId: String?,
) : ProcessOperations {
    override suspend fun run(
        command: String,
        timeoutSeconds: Double?,
        context: OperationContext,
        emit: suspend (String) -> Unit,
    ): Int? {
        context.checkActive()
        return coroutineScope {
            val invocationId = java.util.UUID.randomUUID().toString()
            var finished = false
            suspend fun cancelRemote() = withContext(NonCancellable) {
                // A cancelled HTTP call cannot carry cleanup. Use an independent request with a bounded wait.
                withTimeoutOrNull(3_000) {
                    try {
                        client.workerPost(bearerToken, "$baseUrl/v1/process/cancel") {
                            contentType(ContentType.Application.Json)
                            setBody(CancelRequest(context.callId, invocationId))
                        }.requireSuccess()
                    } catch (_: Exception) {
                        // The host receipt remains unknown if the execution plane is unavailable.
                    }
                }
            }
            val watcher = launch {
                while (isActive && !context.signal.aborted) delay(25)
                if (context.signal.aborted) cancelRemote()
            }
            try {
                val response = client.workerPost(bearerToken, "$baseUrl/v1/process/run") {
                    contentType(ContentType.Application.Json)
                    setBody(ProcessRequest(command, timeoutSeconds, context.callId, invocationId, sessionId, agentId))
                }.requireSuccess().body<ProcessResponse>()
                finished = true
                context.checkActive()
                if (response.output.isNotEmpty()) emit(response.output)
                response.exitCode
            } finally {
                withContext(NonCancellable) {
                    watcher.cancelAndJoin()
                    if (!finished) cancelRemote()
                }
            }
        }
    }
}
