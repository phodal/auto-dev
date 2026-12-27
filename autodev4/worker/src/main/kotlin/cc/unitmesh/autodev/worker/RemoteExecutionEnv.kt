package cc.unitmesh.autodev.worker

import cc.unitmesh.autodev.coding.tools.DirectoryEntry
import cc.unitmesh.autodev.coding.tools.FileOperations
import cc.unitmesh.autodev.coding.tools.GrepLine
import cc.unitmesh.autodev.coding.tools.GrepQuery
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.coding.tools.ProcessOperations
import cc.unitmesh.autodev.coding.tools.SearchOperations
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.ExecutionEnv
import cc.unitmesh.autodev.host.ExecutionEnvFactory
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json

class RemoteExecutionEnv(
    override val target: String,
    private val baseUrl: String,
    private val client: HttpClient = defaultWorkerClient(),
) : ExecutionEnv {
    override val files: FileOperations = RemoteFileOperations(baseUrl, client)
    override val search: SearchOperations = RemoteSearchOperations(baseUrl, client)
    override val process: ProcessOperations = RemoteProcessOperations(baseUrl, client)
}

class RemoteExecutionEnvFactory(
    private val endpoints: Map<String, String>,
    private val client: HttpClient = defaultWorkerClient(),
) : ExecutionEnvFactory {
    override suspend fun create(binding: ExecutionBinding): ExecutionEnv {
        val url = endpoints[binding.target]
            ?: throw IllegalStateException("Execution target ${binding.target} is offline or unavailable")
        try {
            client.post("$url/v1/search/list") {
                contentType(ContentType.Application.Json)
                setBody(PathRequest("."))
            }
        } catch (failure: Exception) {
            throw IllegalStateException("Execution target ${binding.target} is offline or unavailable", failure)
        }
        return RemoteExecutionEnv(binding.target, url, client)
    }
}

fun defaultWorkerClient() = HttpClient(CIO) {
    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
}

private class RemoteFileOperations(
    private val baseUrl: String,
    private val client: HttpClient,
) : FileOperations {
    override suspend fun read(path: String, context: OperationContext): String {
        context.checkActive()
        return client.post("$baseUrl/v1/files/read") {
            contentType(ContentType.Application.Json)
            setBody(PathRequest(path, context.callId))
        }.body<TextResponse>().content
    }

    override suspend fun write(path: String, content: String, expectedContent: String?, context: OperationContext) {
        context.checkActive()
        client.post("$baseUrl/v1/files/write") {
            contentType(ContentType.Application.Json)
            setBody(WriteRequest(path, content, expectedContent, context.callId))
        }
    }
}

private class RemoteSearchOperations(
    private val baseUrl: String,
    private val client: HttpClient,
) : SearchOperations {
    override suspend fun list(path: String, context: OperationContext): List<DirectoryEntry> {
        context.checkActive()
        return client.post("$baseUrl/v1/search/list") {
            contentType(ContentType.Application.Json)
            setBody(PathRequest(path, context.callId))
        }.body<ListResponse>().entries.map { DirectoryEntry(it.name, it.isDirectory) }
    }

    override suspend fun find(path: String, pattern: String, maxResults: Int, context: OperationContext): List<String> {
        context.checkActive()
        return client.post("$baseUrl/v1/search/find") {
            contentType(ContentType.Application.Json)
            setBody(FindRequest(path, pattern, maxResults, context.callId))
        }.body<PathsResponse>().paths
    }

    override suspend fun grep(path: String, query: GrepQuery, maxResults: Int, context: OperationContext): List<GrepLine> {
        context.checkActive()
        return client.post("$baseUrl/v1/search/grep") {
            contentType(ContentType.Application.Json)
            setBody(
                GrepRequest(
                    path, query.pattern, query.glob, query.ignoreCase, query.literal, query.contextLines,
                    maxResults, context.callId,
                )
            )
        }.body<GrepResponse>().lines.map { GrepLine(it.path, it.lineNumber, it.text, it.isMatch) }
    }
}

private class RemoteProcessOperations(
    private val baseUrl: String,
    private val client: HttpClient,
) : ProcessOperations {
    override suspend fun run(
        command: String,
        timeoutSeconds: Double?,
        context: OperationContext,
        emit: suspend (String) -> Unit,
    ): Int? {
        context.checkActive()
        val response = client.post("$baseUrl/v1/process/run") {
            contentType(ContentType.Application.Json)
            setBody(ProcessRequest(command, timeoutSeconds, context.callId))
        }.body<ProcessResponse>()
        if (response.output.isNotEmpty()) emit(response.output)
        return response.exitCode
    }
}
