@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package cc.unitmesh.autodev.ai.provider

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import platform.Foundation.*
import platform.darwin.NSObject

/** One ephemeral session per POST, with a private serial delegate queue. */
class IosChatHttpTransport internal constructor(
    private val start: (NSURLSession, NSURLSessionDataTask) -> Unit
) : ChatHttpTransport {
    constructor() : this({ _, task -> task.resume() })

    override suspend fun post(request: ChatHttpRequest, receive: suspend (Int, Flow<ByteArray>) -> Unit) {
        currentCoroutineContext().ensureActive()
        val post = request.toNativeRequest()
        val config = NSURLSessionConfiguration.ephemeralSessionConfiguration.apply {
            HTTPShouldSetCookies = false
            HTTPCookieStorage = null
            URLCredentialStorage = null
            URLCache = null
        }
        val delegate = ChatDataDelegate()
        val session = NSURLSession.sessionWithConfiguration(config, delegate, delegateQueue = null)
        try {
            start(session, session.dataTaskWithRequest(post))
            receive(delegate.status.await(), delegate.body.consumeAsFlow())
        } finally {
            // Unblock a pending send even if the receiver rejected the status or stopped at [DONE].
            delegate.body.cancel()
            delegate.status.cancel()
            session.invalidateAndCancel()
        }
    }
}

private fun ChatHttpRequest.toNativeRequest(): NSURLRequest {
    val endpoint = requireNotNull(NSURL.URLWithString(url))
    require(endpoint.scheme?.lowercase() in setOf("http", "https") && !endpoint.host.isNullOrEmpty())
    require(endpoint.user == null && endpoint.password == null)
    val post = NSMutableURLRequest(endpoint)
    post.setHTTPMethod("POST")
    post.setHTTPShouldHandleCookies(false)
    for ((name, value) in headers) {
        require(name.isNotEmpty() && name.all { it in '!'..'~' && it !in "()<>@,;:\\\"/[]?={}" })
        require(value.none { it == '\r' || it == '\n' || it == '\u0000' })
        post.setValue(value, forHTTPHeaderField = name)
    }
    val bytes = body.encodeToByteArray()
    if (bytes.isNotEmpty()) bytes.usePinned {
        post.setHTTPBody(NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()))
    }
    return post
}

private class ChatDataDelegate : NSObject(), NSURLSessionDataDelegateProtocol {
    val status = CompletableDeferred<Int>()
    val body = Channel<ByteArray>(8)

    override fun URLSession(
        session: NSURLSession, task: NSURLSessionTask, willPerformHTTPRedirection: NSHTTPURLResponse,
        newRequest: NSURLRequest, completionHandler: (NSURLRequest?) -> Unit
    ) {
        // Return the original 3xx response without forwarding any headers or body.
        completionHandler(null)
    }

    override fun URLSession(
        session: NSURLSession, dataTask: NSURLSessionDataTask, didReceiveResponse: NSURLResponse,
        completionHandler: (NSURLSessionResponseDisposition) -> Unit
    ) {
        val response = didReceiveResponse as? NSHTTPURLResponse
        if (response != null && status.complete(response.statusCode.toInt())) {
            completionHandler(NSURLSessionResponseAllow)
        } else {
            fail()
            completionHandler(NSURLSessionResponseCancel)
        }
    }

    override fun URLSession(session: NSURLSession, dataTask: NSURLSessionDataTask, didReceiveData: NSData) {
        val length = didReceiveData.length
        if (length == 0uL) return
        if (length > Int.MAX_VALUE.toULong()) return fail()
        val bytes = ByteArray(length.toInt())
        bytes.usePinned { didReceiveData.getBytes(it.addressOf(0), length) }
        // Apply backpressure on the session's own queue without dropping or reordering chunks.
        if (body.trySendBlocking(bytes).isFailure) dataTask.cancel()
    }

    override fun URLSession(session: NSURLSession, task: NSURLSessionTask, didCompleteWithError: NSError?) {
        if (didCompleteWithError != null || !status.isCompleted) fail() else body.close()
    }

    private fun fail() {
        // NSError and its userInfo can contain the request URL and credentials.
        val failure = IllegalStateException("Chat completion transport failed")
        status.completeExceptionally(failure)
        body.close(failure)
    }
}
