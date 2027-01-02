package cc.unitmesh.autodev.platform

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class HttpFetch(private val allowPrivate: Boolean = false) : AutoCloseable {
    private val client = HttpClient(CIO) { followRedirects = false }

    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): Pair<Int, String> = withContext(Dispatchers.IO) {
        UrlPolicy.checkPublicHttp(url, allowPrivate)
        val response = client.get(url) { headers.forEach { (key, value) -> header(key, value) } }
        response.status.value to response.bodyAsText()
    }

    suspend fun postJson(url: String, body: String, headers: Map<String, String> = emptyMap(), allowPrivate: Boolean = this.allowPrivate): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            UrlPolicy.checkPublicHttp(url, allowPrivate)
            val response = client.post(url) {
                contentType(ContentType.Application.Json)
                headers.forEach { (key, value) -> header(key, value) }
                setBody(body)
            }
            response.status.value to response.bodyAsText()
        }

    override fun close() = client.close()
}
