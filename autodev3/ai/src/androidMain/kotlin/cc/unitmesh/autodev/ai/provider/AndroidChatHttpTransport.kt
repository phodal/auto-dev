package cc.unitmesh.autodev.ai.provider

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.net.HttpRetryException
import java.net.HttpURLConnection
import java.net.URL

class AndroidChatHttpTransport : ChatHttpTransport {
    override suspend fun post(request: ChatHttpRequest, receive: suspend (Int, Flow<ByteArray>) -> Unit) {
        val connection = io { URL(request.url).openConnection() as HttpURLConnection }
        try {
            val status = connection.send(request)
            receive(status, if (status in 200..299) connection.body() else emptyFlow())
        } finally {
            // Even disconnect can wait on a pending read. Always schedule it, including on cancellation.
            dispatch { runCatching { connection.disconnect() } }
        }
    }

    private suspend fun HttpURLConnection.send(request: ChatHttpRequest): Int {
        val context = currentCoroutineContext()
        return io {
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = 15_000
            readTimeout = 120_000
            requestMethod = "POST"
            doOutput = true
            request.headers.forEach { (name, value) -> setRequestProperty(name, value) }
            val bytes = request.body.encodeToByteArray()
            setFixedLengthStreamingMode(bytes.size)
            context.ensureActive()
            outputStream.use {
                context.ensureActive()
                it.write(bytes)
            }
            try {
                responseCode
            } catch (e: HttpRetryException) {
                e.responseCode()
            }.also { check(it in 100..599) }
        }
    }

    private fun HttpURLConnection.body() = flow {
        val input = io { inputStream }
        val buffer = ByteArray(8192)
        while (true) {
            val count = io { input.read(buffer) }
            if (count < 0) break
            emit(buffer.copyOf(count))
        }
    }

    private suspend fun <T> io(block: () -> T): T {
        val context = currentCoroutineContext()
        return try {
            dispatch { context.ensureActive(); block() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Redact after resumption so the exception cannot retain a native cause or a full URL.
            throw IOException("Chat completion transport failed")
        }
    }

    // Socket reads can ignore interrupts. Let cancellation reach finally without waiting for the worker.
    private suspend fun <T> dispatch(block: () -> T): T = suspendCancellableCoroutine { pending ->
        Dispatchers.IO.dispatch(pending.context) { pending.resumeWith(runCatching(block)) }
    }
}
