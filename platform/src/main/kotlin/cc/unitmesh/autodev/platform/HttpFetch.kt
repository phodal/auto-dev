package cc.unitmesh.autodev.platform

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class HttpExchange(
    val status: Int,
    val headers: Map<String, String>,
    val body: String,
) {
    fun header(name: String): String? = headers[name.lowercase()]
}

class HttpFetch(private val allowPrivate: Boolean = false) : AutoCloseable {
    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): Pair<Int, String> =
        exchange("GET", url, headers).let { it.status to it.body }

    suspend fun postJson(url: String, body: String, headers: Map<String, String> = emptyMap(), allowPrivate: Boolean = this.allowPrivate): Pair<Int, String> =
        exchange("POST", url, headers + ("Content-Type" to "application/json"), body, allowPrivate).let { it.status to it.body }

    suspend fun exchange(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        allowPrivate: Boolean = this.allowPrivate,
        credentialsInUrl: Boolean = false,
    ): HttpExchange = withContext(Dispatchers.IO) {
        rejectCleartextCredentials(url, headers, allowPrivate, credentialsInUrl)
        pinnedExchange(method, url, headers, body, allowPrivate)
    }

    override fun close() = Unit
}

private val credentialHeaders = setOf("authorization", "proxy-authorization", "x-api-key", "api-key", "webhook-signature")

private fun rejectCleartextCredentials(
    url: String,
    headers: Map<String, String>,
    allowPrivate: Boolean,
    credentialsInUrl: Boolean = false,
) {
    val headerCredential = headers.keys.any { it.lowercase() in credentialHeaders }
    if (!headerCredential && !credentialsInUrl) return
    if (URI(url).scheme == "https") return
    require(allowPrivate) { "Credential headers require HTTPS" }
}

/** Connect to an address that already passed the private-network check, keeping Host and TLS SNI. */
private suspend fun pinnedExchange(
    method: String,
    url: String,
    headers: Map<String, String>,
    body: String?,
    allowPrivate: Boolean,
): HttpExchange {
    val addresses = UrlPolicy.resolvePublicHttp(url, allowPrivate)
    val uri = URI(url)
    val port = if (uri.port > 0) uri.port else if (uri.scheme == "https") 443 else 80
    val path = buildString {
        append(uri.rawPath?.ifBlank { "/" } ?: "/")
        uri.rawQuery?.let { append('?').append(it) }
    }
    var last: Exception? = null
    val retryAfterWrite = method.equals("GET", true) || method.equals("HEAD", true)
    for (address in addresses) {
        val transmitted = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            currentCoroutineContext().ensureActive()
            return withCancellableSocket { raw ->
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
                // Mark transmission before the first write so a later read timeout cannot replay a POST.
                transmitted.set(true)
                socket.getOutputStream().write(request.toByteArray())
                if (payload.isNotEmpty()) socket.getOutputStream().write(payload)
                socket.getOutputStream().flush()
                readHttpResponse(readBounded(socket.getInputStream(), 1_048_576))
            }
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (transmitted.get() && !retryAfterWrite) throw failure
            last = failure
        }
    }
    throw last ?: IllegalStateException("No reachable address for $url")
}

// Closing the underlying socket also interrupts a blocking TLS handshake or response read.
private suspend fun <T> withCancellableSocket(exchange: (Socket) -> T): T = suspendCancellableCoroutine { continuation ->
    val socket = Socket()
    continuation.invokeOnCancellation { runCatching { socket.close() } }
    if (continuation.isActive) continuation.resumeWith(runCatching { socket.use(exchange) })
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

private fun readHttpResponse(bytes: ByteArray): HttpExchange {
    val split = indexOfHeaderBody(bytes)
    val header = if (split >= 0) bytes.copyOfRange(0, split).decodeToString() else bytes.decodeToString()
    val rawBody = if (split >= 0) bytes.copyOfRange(split + 4, bytes.size) else ByteArray(0)
    val lines = header.lineSequence().toList()
    val status = lines.firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: 0
    val headers = linkedMapOf<String, String>()
    lines.drop(1).forEach { line ->
        val colon = line.indexOf(':')
        if (colon <= 0) return@forEach
        val name = line.substring(0, colon).trim().lowercase()
        val value = line.substring(colon + 1).trim()
        headers[name] = if (name in headers) headers.getValue(name) + ", " + value else value
    }
    val bodyBytes = if (header.contains("Transfer-Encoding: chunked", ignoreCase = true)) {
        decodeChunked(rawBody)
    } else rawBody
    return HttpExchange(status, headers, bodyBytes.decodeToString())
}

/** Decode HTTP chunked framing on the raw bytes so multi-byte characters stay intact. */
private fun decodeChunked(body: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    var offset = 0
    while (offset < body.size) {
        val lineEnd = indexOfCrlf(body, offset)
        if (lineEnd < 0) break
        val sizeLine = body.copyOfRange(offset, lineEnd).decodeToString()
        val size = sizeLine.substringBefore(';').trim().toIntOrNull(16)
            ?: throw IllegalArgumentException("Invalid chunk size")
        require(size >= 0) { "Invalid chunk size" }
        if (size == 0) break
        val start = lineEnd + 2
        require(start <= body.size && size <= body.size - start) { "Invalid chunk size" }
        val end = start + size
        if (end > start) out.write(body, start, end - start)
        offset = start + size + 2
    }
    return out.toByteArray()
}

private fun indexOfHeaderBody(bytes: ByteArray): Int {
    for (i in 0..bytes.size - 4) {
        if (bytes[i] == CR && bytes[i + 1] == LF && bytes[i + 2] == CR && bytes[i + 3] == LF) return i
    }
    return -1
}

private fun indexOfCrlf(bytes: ByteArray, from: Int): Int {
    var i = from
    while (i < bytes.size - 1) {
        if (bytes[i] == CR && bytes[i + 1] == LF) return i
        i++
    }
    return -1
}

private const val CR = '\r'.code.toByte()
private const val LF = '\n'.code.toByte()
