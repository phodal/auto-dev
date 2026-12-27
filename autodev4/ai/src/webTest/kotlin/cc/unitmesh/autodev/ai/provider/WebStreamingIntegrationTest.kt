@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.js.JsAny
import kotlin.js.js
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class WebStreamingIntegrationTest {
    private val model = Model(buildJsonObject {
        put("id", "model")
        put("provider", "openai")
        put("api", "openai-responses")
        put("baseUrl", "https://fixture.invalid/v1")
    })
    private val completed = """{"type":"response.completed","response":{"id":"resp","status":"completed"}}"""

    private inner class Turn(scope: CoroutineScope, provider: OpenAIResponses, id: String) {
        val signal = AbortSignal()
        private val frames = Channel<AssistantFrame>(Channel.UNLIMITED)
        val result = scope.async {
            val request = ModelRequest(model, listOf(Message.user("go")), signal, sessionId = id)
            try {
                provider.stream(request) { frames.send(it) }
            } finally {
                frames.close()
            }
        }

        suspend fun next(type: String) = frames.receive().also { assertEquals(type, it.type) }
    }

    @Test
    fun streamsSplitToolArgumentsAndReleasesOnCompletedWithoutEof() = runTest(timeout = 5.seconds) {
        val client = streamingClient()
        val turn = Turn(this, OpenAIResponses(FetchChatHttpTransport(client)), "tools")
        turn.next("start")
        val body = client.body("tools")
        val tool = """{"type":"function_call","id":"fc","call_id":"call","name":"read","arguments":""}"""
        body.event("""{"type":"response.output_item.added","output_index":0,"item":$tool}""")
        turn.next("toolcall_start")

        suspend fun append(part: String, expectedPath: String) {
            val delta = JsonPrimitive(part)
            body.event("""{"type":"response.function_call_arguments.delta","output_index":0,"delta":$delta}""")
            val frame = turn.next("toolcall_delta")
            assertEquals(part, frame.fields.string("delta"))
            assertEquals(expectedPath, frame.partial.calls.single().arguments.string("path"))
        }
        val prefix = "\u4e2d"
        val suffix = "\ud83e\uddea"
        append("{\"path\":\"$prefix", prefix)
        append("$suffix\"}", prefix + suffix)

        // A repeated argument payload on the closing item could mask lost deltas.
        body.event("""{"type":"response.output_item.done","output_index":0,"item":$tool}""")
        turn.next("toolcall_end")
        body.assertOpen()
        body.event(completed)
        val answer = turn.result.await()
        assertEquals(StopReason.TOOL_USE, answer.stopReason)
        assertEquals("resp", answer.fields.string("responseId"))
        assertEquals(prefix + suffix, answer.calls.single().arguments.string("path"))
        body.assertReleased()
    }

    @Test
    fun releasesOnFailedTerminalWithoutEof() = runTest(timeout = 5.seconds) {
        val client = streamingClient()
        val turn = Turn(this, OpenAIResponses(FetchChatHttpTransport(client)), "failure")
        turn.next("start")
        val body = client.body("failure")
        body.assertOpen()
        body.event("""{"type":"response.failed","response":{"id":"bad","status":"failed","error":{"code":"server_error"}}}""")
        val answer = turn.result.await()
        assertEquals(StopReason.ERROR, answer.stopReason)
        assertEquals("failed", answer.fields.string("rawStopReason"))
        assertEquals("bad", answer.fields.string("responseId"))
        body.assertReleased()
    }

    @Test
    fun abortingOnePendingReadKeepsTheOtherSessionStreaming() = runTest(timeout = 5.seconds) {
        val client = streamingClient()
        val provider = OpenAIResponses(FetchChatHttpTransport(client))
        val first = Turn(this, provider, "first")
        val second = Turn(this, provider, "second")
        first.next("start")
        second.next("start")
        val a = client.body("first")
        val b = client.body("second")
        val item = """{"type":"message","id":"msg"}"""
        for ((turn, body) in listOf(first to a, second to b)) {
            body.event("""{"type":"response.output_item.added","output_index":0,"item":$item}""")
            turn.next("text_start")
        }
        a.textDelta("one")
        b.textDelta("two")
        assertEquals("one", first.next("text_delta").partial.text)
        assertEquals("two", second.next("text_delta").partial.text)
        a.assertOpen()
        b.assertOpen()

        first.signal.abort()
        val interrupted = first.result.await()
        assertEquals(StopReason.ABORTED, interrupted.stopReason)
        assertEquals("one", interrupted.text)
        a.assertReleased()
        b.assertOpen()
        b.textDelta(" more")
        assertEquals("two more", second.next("text_delta").partial.text)
        b.event("""{"type":"response.output_item.done","output_index":0,"item":$item}""")
        second.next("text_end")
        b.event(completed)
        val answer = second.result.await()
        assertEquals(StopReason.STOP, answer.stopReason)
        assertEquals("two more", answer.text)
        b.assertReleased()
    }
}

private external interface StreamingClient : FetchClient {
    fun body(id: String): StreamingBody
}

private external interface StreamingBody : JsAny {
    fun push(text: String)
    fun locked(): Boolean
    fun aborted(): Boolean
    val cancelled: Boolean
}

private fun StreamingBody.event(json: String) = push("data: $json\n\n")

private fun StreamingBody.textDelta(text: String) {
    val delta = JsonPrimitive(text)
    event("""{"type":"response.output_text.delta","output_index":0,"delta":$delta}""")
}

private fun StreamingBody.assertOpen() {
    assertTrue(locked())
    assertFalse(aborted())
    assertFalse(cancelled)
}

private fun StreamingBody.assertReleased() {
    assertFalse(locked())
    assertTrue(cancelled)
    assertTrue(aborted())
}

// Route by the actual request header, independent of coroutine scheduling.
// No stream sends EOF. Even cancellation acknowledgement stays pending.
private fun streamingClient(): StreamingClient = js("""
    (function() {
        var bodies = new Map();
        return {
            body: function(id) { return bodies.get(id); },
            fetch: function(url, init) {
                var source;
                var body = {cancelled: false};
                var stream = new ReadableStream({
                    start: function(controller) { source = controller; },
                    cancel: function() {
                        body.cancelled = true;
                        return new Promise(function() {});
                    }
                });
                body.locked = function() { return stream.locked; };
                body.aborted = function() { return init.signal.aborted; };
                body.push = function(text) {
                    var bytes = new TextEncoder().encode(text);
                    for (var i = 0; i < bytes.length; i += 2) source.enqueue(bytes.subarray(i, i + 2));
                };
                bodies.set(init.headers.get('session-id'), body);
                return Promise.resolve(new Response(stream, {headers: {'Content-Type': 'text/event-stream'}}));
            }
        };
    })()
""")
