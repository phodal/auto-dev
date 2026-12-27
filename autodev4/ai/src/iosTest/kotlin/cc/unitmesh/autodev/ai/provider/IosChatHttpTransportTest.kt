@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package cc.unitmesh.autodev.ai.provider

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.runTest
import platform.Foundation.*
import kotlin.test.*

class IosChatHttpTransportTest {
    private val request = ChatHttpRequest(
        "https://example.invalid/chat?key=secret", mapOf("Authorization" to "Bearer secret"), "{}"
    )

    // Keep the real task suspended and drive the session's delegate directly. No network access.
    private fun isolated(callbacks: NSURLSessionDataDelegateProtocol.(NSURLSession, NSURLSessionDataTask) -> Unit) =
        IosChatHttpTransport { session, task ->
            val delegate = session.delegate as NSURLSessionDataDelegateProtocol
            delegate.callbacks(session, task)
        }

    private fun response(status: Long) =
        NSHTTPURLResponse(requireNotNull(NSURL.URLWithString(request.url)), status, "HTTP/1.1", null)

    private fun ByteArray.data() = usePinned { NSData.create(bytes = it.addressOf(0), length = size.toULong()) }

    @Test
    fun drainsBufferedBytesOnNormalCompletion() = runTest {
        val bytes = byteArrayOf(0, -1, 42)
        val transport = isolated { session, task ->
            URLSession(session, task, response(201)) { }
            URLSession(session, task, didReceiveData = bytes.data())
            URLSession(session, task, didCompleteWithError = null)
        }
        val received = mutableListOf<Byte>()
        transport.post(request) { status, body ->
            assertEquals(201, status)
            body.collect { received.addAll(it.toList()) }
        }
        assertEquals(bytes.toList(), received)
    }

    @Test
    fun streamsSplitUtf8AndStopsAtDoneWithoutTaskCompletion() = runTest {
        val transport = isolated { session, task ->
            val post = assertNotNull(task.originalRequest)
            assertEquals("POST", post.HTTPMethod)
            assertEquals("Bearer secret", post.valueForHTTPHeaderField("Authorization"))
            assertFalse(post.HTTPShouldHandleCookies)
            assertNull(session.configuration.HTTPCookieStorage)
            assertNull(session.configuration.URLCredentialStorage)
            URLSession(session, task, response(200)) { assertEquals(NSURLSessionResponseAllow, it) }
            val bytes = "data: \u4e2d\n\ndata: [DONE]\n\n".encodeToByteArray()
            URLSession(session, task, didReceiveData = bytes.copyOfRange(0, 7).data())
            URLSession(session, task, didReceiveData = bytes.copyOfRange(7, bytes.size).data())
        }
        val events = mutableListOf<String>()
        val statuses = mutableListOf<Int>()
        transport.post(request) { status, body ->
            statuses.add(status)
            body.readEvents { events.add(it) }
        }
        assertEquals(listOf(200), statuses)
        assertEquals(listOf("\u4e2d"), events)
    }

    @Test
    fun declinesRedirectAndReturnsOriginalStatusWithoutReadingBody() = runTest {
        val transport = isolated { session, task ->
            val redirect = response(307)
            val target = NSURLRequest(requireNotNull(NSURL.URLWithString("https://other.invalid/")))
            var declined = false
            URLSession(session, task, redirect, target) { declined = it == null }
            assertTrue(declined)
            URLSession(session, task, redirect) { assertEquals(NSURLSessionResponseAllow, it) }
        }
        var received = 0
        transport.post(request) { status, _ -> received = status }
        assertEquals(307, received)
    }

    @Test
    fun reportsNativeFailureBeforeOrAfterHeadersWithoutSecrets() = runTest {
        for (headers in listOf(false, true)) {
            val transport = isolated { session, task ->
                if (headers) URLSession(session, task, response(200)) { }
                URLSession(session, task, didCompleteWithError = NSError.errorWithDomain("secret", -1, null))
            }
            var received = false
            val error = assertFailsWith<IllegalStateException> {
                transport.post(request) { _, body ->
                    received = true
                    body.collect()
                }
            }
            assertEquals(headers, received)
            assertFalse(error.toString().contains("secret"))
            assertNull(error.cause)
        }
    }

    @Test
    fun cancellationReleasesTaskWhileWaitingForHeadersOrBody() = runTest {
        for (headers in listOf(false, true)) {
            lateinit var pending: NSURLSessionDataTask
            val transport = isolated { session, task ->
                pending = task
                if (headers) URLSession(session, task, response(200)) { }
            }
            val call = launch(start = CoroutineStart.UNDISPATCHED) {
                transport.post(request) { _, body -> body.collect() }
            }
            assertTrue(call.isActive)
            call.cancelAndJoin()
            // Foundation completes cancellation asynchronously, outside the test scheduler.
            withContext(Dispatchers.Default) {
                withTimeout(5000) {
                    while (pending.state != NSURLSessionTaskStateCompleted) delay(10)
                }
            }
        }
    }
}
