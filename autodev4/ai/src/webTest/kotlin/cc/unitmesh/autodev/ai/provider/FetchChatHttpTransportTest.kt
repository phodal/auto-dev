@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.js.js
import kotlin.test.*

class FetchChatHttpTransportTest {
    private val request = ModelRequest(
        Model(buildJsonObject {
            put("id", "chat")
            put("baseUrl", "https://example.invalid/v1")
        }),
        listOf(Message.user("ping")), AbortSignal(),
        options = buildJsonObject { put("apiKey", "fixture-only") }
    )

    @Test
    fun streamsSplitUtf8BeforeDoneAndReleasesTheOpenBody() = runTest {
        val client = fixture()
        val provider = OpenAIChatCompletions(FetchChatHttpTransport(client))
        client.push("data: {\"choices\":[{\"delta\":{\"content\":\"\u4e2d\"}}]}\n\n")
        val answer = provider.stream(request) {
            if (it.type == "text_delta") {
                client.push("data: {\"choices\":[{\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
            }
        }
        assertEquals(StopReason.STOP, answer.stopReason)
        assertEquals("\u4e2d", answer.text)
        assertTrue(client.validRequest)
        assertTrue(client.cancelled)
        assertFalse(client.locked())
    }

    @Test
    fun abortsWhileWaitingForBodyBytes() = runTest {
        val client = fixture()
        val provider = OpenAIChatCompletions(FetchChatHttpTransport(client))
        val started = CompletableDeferred<Unit>()
        val answer = async {
            provider.stream(request) { if (it.type == "start") started.complete(Unit) }
        }
        started.await()
        assertTrue(client.locked())
        request.signal.abort()
        assertEquals(StopReason.ABORTED, answer.await().stopReason)
        assertTrue(client.aborted())
        assertTrue(client.cancelled)
        assertFalse(client.locked())
    }

    @Test
    fun cancelsFetchBeforeHeadersArrive() = runTest {
        val client = fixture()
        client.pending = true
        val call = launch(start = CoroutineStart.UNDISPATCHED) {
            FetchChatHttpTransport(client).post(request.chatRequest()) { _, _ -> fail("Unexpected response") }
        }
        assertFalse(client.aborted())
        call.cancelAndJoin()
        assertTrue(client.aborted())
    }

    @Test
    fun hidesNativeRejectionDetails() = runTest {
        val client = fixture()
        client.reject = true
        val failure = assertFailsWith<IllegalStateException> {
            FetchChatHttpTransport(client).post(request.chatRequest()) { _, _ -> fail("Unexpected response") }
        }
        assertFalse("fixture-only" in failure.toString())
        assertNull(failure.cause)
    }
}

private external interface Fixture : FetchClient {
    var pending: Boolean
    var reject: Boolean
    val validRequest: Boolean
    val cancelled: Boolean
    fun push(text: String)
    fun locked(): Boolean
    fun aborted(): Boolean
}

// Only fetch is replaced. The stream stays open until the transport cancels it.
private fun fixture(): Fixture = js("""
    (function() {
        var source;
        var client = {cancelled: false};
        var stream = new ReadableStream({
            start: function(controller) { source = controller; },
            cancel: function() { client.cancelled = true; }
        });
        client.fetch = function(url, init) {
            client.aborted = function() { return init.signal.aborted; };
            var auth = init.headers.get('authorization');
            client.validRequest = url === 'https://example.invalid/v1/chat/completions' &&
                init.method === 'POST' && init.redirect === 'error' && init.credentials === 'omit' &&
                auth === 'Bearer fixture-only' && JSON.parse(init.body).stream === true;
            if (client.reject) return Promise.reject(new Error(auth));
            if (client.pending) return new Promise(function(resolve, reject) {
                init.signal.addEventListener('abort', function() { reject(new Error('aborted')); });
            });
            return Promise.resolve(new Response(stream));
        };
        client.locked = function() { return stream.locked; };
        client.push = function(text) {
            var bytes = new TextEncoder().encode(text);
            for (var i = 0; i < bytes.length; i++) source.enqueue(bytes.subarray(i, i + 1));
        };
        return client;
    })()
""")
