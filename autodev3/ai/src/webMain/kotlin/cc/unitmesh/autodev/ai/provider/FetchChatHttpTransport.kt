@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package cc.unitmesh.autodev.ai.provider

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.*

/** Streaming Fetch transport for browsers and Node.js 22+. */
class FetchChatHttpTransport internal constructor(
    private val client: FetchClient,
    private val onStatus: ((Int, String) -> Unit)? = null,
) : ChatHttpTransport {
    constructor() : this(globalClient())
    constructor(onStatus: (Int, String) -> Unit) : this(globalClient(), onStatus)

    override suspend fun post(request: ChatHttpRequest, receive: suspend (Int, Flow<ByteArray>) -> Unit) {
        currentCoroutineContext().ensureActive()
        val controller = AbortController()
        var reader: FetchReader? = null
        try {
            val response = awaitFetch {
                val init = options(request.body, controller.signal)
                request.headers.forEach { (name, value) -> init.headers.set(name, value) }
                client.fetch(request.url, init)
            }
            reader = response.body?.getReader()
            onStatus?.invoke(response.status, response.statusText.orEmpty())
            receive(response.status, flow {
                val source = reader ?: return@flow
                while (true) {
                    val chunk = awaitFetch { source.read() }
                    if (chunk.done) break
                    val bytes = chunk.value
                    emit(ByteArray(bytes.length) { bytes.at(it).toByte() })
                }
            })
        } finally {
            // The receiver may stop at [DONE] or reject the status before reading.
            reader?.let {
                val _ = it.cancel().catch<JsAny?> { null }
                it.releaseLock()
            }
            controller.abort()
        }
    }
}

// Keep native exceptions (including invalid header values) out of the coroutine.
private suspend fun <T : JsAny> awaitFetch(start: () -> Promise<T>): T =
    suspendCancellableCoroutine { continuation ->
        fun fail() = continuation.resumeWithException(IllegalStateException("Chat completion transport failed"))
        try {
            val _ = start().then<JsAny?>({ continuation.resume(it); null }, { fail(); null })
        } catch (_: Throwable) {
            fail()
        }
    }

private fun globalClient(): FetchClient = js("globalThis")

private fun options(body: String, signal: JsAny): FetchOptions = js(
    "({method: 'POST', headers: new Headers(), body: body, signal: signal, redirect: 'error', credentials: 'omit'})"
)

private external class AbortController : JsAny {
    val signal: JsAny
    fun abort()
}

internal external interface FetchClient : JsAny {
    fun fetch(url: String, init: FetchOptions): Promise<FetchResponse>
}

internal external interface FetchOptions : JsAny {
    val headers: FetchHeaders
}

internal external interface FetchHeaders : JsAny {
    fun set(name: String, value: String)
}

internal external interface FetchResponse : JsAny {
    val status: Int
    val statusText: String?
    val body: FetchBody?
}

internal external interface FetchBody : JsAny {
    fun getReader(): FetchReader
}

internal external interface FetchReader : JsAny {
    fun read(): Promise<FetchRead>
    fun cancel(): Promise<JsAny?>
    fun releaseLock()
}

internal external interface FetchRead : JsAny {
    val done: Boolean
    val value: FetchBytes
}

internal external interface FetchBytes : JsAny {
    val length: Int
    fun at(index: Int): Int
}
