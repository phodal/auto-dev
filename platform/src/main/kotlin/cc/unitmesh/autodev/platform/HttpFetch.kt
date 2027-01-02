package cc.unitmesh.autodev.platform

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

class HttpFetch(private val allowPrivate: Boolean = false) : AutoCloseable {
    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): Pair<Int, String> = withContext(Dispatchers.IO) {
        rejectCleartextCredentials(url, headers, allowPrivate)
        pinnedExchange("GET", url, headers, null, allowPrivate)
    }

    suspend fun postJson(url: String, body: String, headers: Map<String, String> = emptyMap(), allowPrivate: Boolean = this.allowPrivate): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            rejectCleartextCredentials(url, headers, allowPrivate)
            pinnedExchange("POST", url, headers + ("Content-Type" to "application/json"), body, allowPrivate)
        }

    override fun close() = Unit
}

private val credentialHeaders = setOf("authorization", "proxy-authorization", "x-api-key", "api-key", "webhook-signature")

private fun rejectCleartextCredentials(url: String, headers: Map<String, String>, allowPrivate: Boolean) {
    if (headers.keys.none { it.lowercase() in credentialHeaders }) return
    if (URI(url).scheme == "https") return
    require(allowPrivate) { "Credential headers require HTTPS" }
}

/** Connect to an address that already passed the private-network check, keeping Host and TLS SNI. */
internal fun pinnedExchange(
    method: String,
    url: String,
    headers: Map<String, String>,
    body: String?,
    allowPrivate: Boolean,
): Pair<Int, String> {
    val addresses = UrlPolicy.resolvePublicHttp(url, allowPrivate)
    val uri = URI(url)
    val port = if (uri.port > 0) uri.port else if (uri.scheme == "https") 443 else 80
    val path = buildString {
        append(uri.rawPath?.ifBlank { "/" } ?: "/")
        uri.rawQuery?.let { append('?').append(it) }
    }
    var last: Exception? = null
    for (address in addresses) {
        try {
            Socket().use { raw ->
                raw.connect(InetSocketAddress(address, port), 10_000)
                raw.soTimeout = 30_000
                val socket = if (uri.scheme == "https") {
                    val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                        .createSocket(raw, uri.host, port, true) as SSLSocket
                    val params = ssl.sslParameters
                    params.serverNames = listOf(SNIHostName(uri.host))
                    params.endpointIdentificationAlgorithm = "HTTPS"
                    ssl.sslParameters = params
                    ssl.startHandshake()
                    ssl
                } else raw
                val payload = body.orEmpty().toByteArray()
                val request = buildString {
                    append("$method $path HTTP/1.1\r\n")
                    append("Host: ${uri.host}${if (uri.port > 0) ":${uri.port}" else ""}\r\n")
                    append("Connection: close\r\n")
                    headers.forEach { (key, value) ->
                        if (!key.equals("Host", true) && !key.equals("Content-Length", true)) append("$key: $value\r\n")
                    }
                    if (body != null) append("Content-Length: ${payload.size}\r\n")
                    append("\r\n")
                }
                socket.getOutputStream().write(request.toByteArray())
                if (payload.isNotEmpty()) socket.getOutputStream().write(payload)
                socket.getOutputStream().flush()
                return readHttpResponse(readBounded(socket.getInputStream(), 1_048_576))
            }
        } catch (failure: Exception) {
            last = failure
        }
    }
    throw last ?: IllegalStateException("No reachable address for $url")
}

private fun readBounded(input: java.io.InputStream, limit: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    var total = 0
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        total += n
        require(total <= limit) { "HTTP response exceeds $limit bytes" }
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

private fun readHttpResponse(bytes: ByteArray): Pair<Int, String> {
    val text = bytes.decodeToString()
    val split = text.indexOf("\r\n\r\n")
    val header = if (split >= 0) text.substring(0, split) else text
    var body = if (split >= 0) text.substring(split + 4) else ""
    val status = header.lineSequence().first().split(' ').getOrNull(1)?.toIntOrNull() ?: 0
    if (header.contains("Transfer-Encoding: chunked", ignoreCase = true)) {
        body = decodeChunked(body)
    }
    return status to body
}

private fun decodeChunked(body: String): String {
    val out = ByteArrayOutputStream()
    var rest = body
    while (rest.isNotEmpty()) {
        val lineEnd = rest.indexOf("\r\n")
        if (lineEnd < 0) break
        val size = rest.substring(0, lineEnd).substringBefore(';').trim().toIntOrNull(16) ?: break
        if (size == 0) break
        val start = lineEnd + 2
        val chunk = rest.substring(start, (start + size).coerceAtMost(rest.length))
        out.write(chunk.toByteArray())
        rest = rest.drop(start + size + 2)
    }
    return out.toString(Charsets.UTF_8)
}
