package cc.unitmesh.autodev.ai.provider

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.coroutines.resumeWithException

/** JDK 17 transport. The default client does not redirect authenticated requests. */
class JdkChatHttpTransport(private val client: HttpClient = HttpClient.newHttpClient()) : ChatHttpTransport {
    override suspend fun post(request: ChatHttpRequest, receive: suspend (Int, Flow<ByteArray>) -> Unit) {
        val builder = HttpRequest.newBuilder(URI.create(request.url))
        request.headers.forEach { (name, value) -> builder.header(name, value) }
        val post = builder.POST(HttpRequest.BodyPublishers.ofString(request.body)).build()
        val response = send(post)
        response.body().use { input ->
            receive(response.statusCode(), flow {
                val buffer = ByteArray(8192)
                while (true) {
                    val n = withContext(Dispatchers.IO) {
                        // JDK 17 may ignore interrupts while waiting for the next HTTP body buffer.
                        suspendCancellableCoroutine<Int> { read ->
                            read.invokeOnCancellation { input.close() }
                            read.resumeWith(runCatching { input.read(buffer) })
                        }
                    }
                    if (n < 0) break
                    emit(buffer.copyOf(n))
                }
            })
        }
    }

    private suspend fun send(request: HttpRequest): HttpResponse<InputStream> =
        suspendCancellableCoroutine { continuation ->
            val pending = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
            continuation.invokeOnCancellation { pending.cancel(true) }
            pending.whenComplete { response, failure ->
                if (failure != null) continuation.resumeWithException(failure)
                else continuation.resume(response) { _, unused, _ -> unused.body().close() }
            }
        }
}
