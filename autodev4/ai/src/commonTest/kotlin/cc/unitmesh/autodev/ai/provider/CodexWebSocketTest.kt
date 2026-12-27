@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

class CodexWebSocketTest {
    private val token = "fixture-token"
    private val user = Message.user("hello")
    private val noHttp = ChatHttpTransport { _, _ -> fail("Unexpected SSE replay") }
    private fun message(id: String) =
        """{"type":"response.completed","response":{"id":"$id","status":"completed","usage":{"total_tokens":2}}}"""

    private fun request(
        session: String = "one", endpoint: String = "https://local.invalid/test", identity: String = "local",
        account: String = "a", credential: String = token, disabled: Boolean = false,
        transport: String = "websocket-cached",
    ) = ModelRequest(Model(buildJsonObject {
        put("api", "openai-codex-responses")
        put("provider", "fixture")
        put("id", "test")
        put("baseUrl", endpoint)
    }), listOf(user), AbortSignal(), sessionId = session, options = buildJsonObject {
        put("apiKey", credential)
        put("accountId", account)
        put("transport", transport)
        put("timeoutMs", 1000)
        put("websocketConnectTimeoutMs", 80)
        if (disabled) put("cacheRetention", "none")
        putJsonObject("identity") { put("client", identity) }
    })

    private class LocalSocket(val respond: (LocalSocket, JsonObject) -> Unit) : CodexWebSocket {
        val sent = mutableListOf<JsonObject>()
        val events = Channel<String>(Channel.UNLIMITED)
        val closed = mutableListOf<String>()
        var idle = 0
        override val isOpen: Boolean get() = closed.isEmpty()
        override suspend fun send(text: String) {
            val body = Json.parseToJsonElement(text).jsonObject
            sent += body
            respond(this, body)
        }
        override suspend fun receive() = events.receive()
        override fun idle() { idle++ }
        override fun close(reason: String) {
            closed += reason
            events.cancel()
        }
    }

    private inner class Factory : CodexWebSocketFactory {
        val sockets = mutableListOf<LocalSocket>()
        val addresses = mutableListOf<String>()
        private val keys = mutableMapOf<String, Int>()
        var delayConnect = false
        var reply: (LocalSocket, JsonObject) -> Unit = { socket, _ ->
            socket.events.trySend(message("r${socket.sent.size}"))
        }

        override fun fingerprint(scope: String) = keys.getOrPut(scope) { keys.size }.toString()
        override suspend fun connect(url: String, headers: Map<String, String>): CodexWebSocket {
            assertTrue(url.startsWith("wss://"))
            assertFalse(token in url)
            assertFalse("content-type" in headers || "accept" in headers)
            assertEquals(headers["session-id"], headers["x-client-request-id"])
            assertEquals("responses_websockets=2026-02-06", headers["openai-beta"])
            addresses.add(url)
            if (delayConnect) awaitCancellation()
            return LocalSocket { socket, body -> reply(socket, body) }.also(sockets::add)
        }
    }

    @Test
    fun cacheScopeIncludesFullSessionEndpointAccountCredentialsAndIdentity() = runTest {
        val factory = Factory()
        val pool = CodexWebSocketSessions(factory, backgroundScope) { testScheduler.currentTime }
        val provider = CodexResponses(noHttp, pool)
        val long = "s".repeat(70)
        try {
            for (query in listOf(
                request(), request(endpoint = "https://other.invalid/test"), request(account = "b"),
                request(credential = "new-fixture"), request(identity = "other-app"), request("two"),
                request(long + "a"), request(long + "b"), request(),
            )) assertEquals(StopReason.STOP, provider.stream(query) {}.stopReason)
            assertEquals(8, factory.sockets.size)
            assertEquals(2, factory.sockets.first().idle)
            assertEquals("1", pool.stats("one")?.string("connectionsReused"))
            assertFalse(token in pool.stats("one").toString())
            pool.close("one")
            assertTrue(factory.sockets.take(5).all { it.closed.size == 1 })
            assertTrue(factory.sockets.drop(5).all { it.isOpen })
            pool.resetStats("one")
            assertNull(pool.stats("one"))
            assertNotNull(pool.stats("two"))
            advanceTimeBy(300_001)
            runCurrent()
            assertTrue(factory.sockets.all { it.closed.size == 1 })
        } finally {
            pool.close()
        }
    }

    @Test
    fun cachedInputRequiresMatchingPrefixAndReleasesOneShotSockets() = runTest {
        val factory = Factory()
        val pool = CodexWebSocketSessions(factory, backgroundScope)
        val provider = CodexResponses(noHttp, pool)
        try {
            val first = request()
            val result = provider.stream(first) {}
            val next = Message.user("again")
            provider.stream(first.copy(messages = listOf(user, result, next))) {}
            provider.stream(first.copy(messages = listOf(Message.user("changed"), result, next))) {}
            val bodies = factory.sockets.single().sent
            assertEquals("r1", bodies[1].string("previous_response_id"))
            assertEquals(1, bodies[1].objects("input").size)
            assertNull(bodies[2]["previous_response_id"])
            assertTrue(bodies.all { it.string("type") == "response.create" && it.string("store") == "false" })
            repeat(2) { provider.stream(request("private", disabled = true)) {} }
            assertNull(pool.stats("private"))
            assertEquals(3, factory.sockets.size)
            assertTrue(factory.sockets.drop(1).all { it.closed.size == 1 })
        } finally {
            pool.close()
        }
    }

    @Test
    fun preflightAndActiveAbortDoNotReplayAndClosingACachedScopeCancelsItsActiveRuns() = runTest {
        val factory = Factory()
        val pool = CodexWebSocketSessions(factory, backgroundScope)
        val provider = CodexResponses(noHttp, pool)
        val stopped = request().also { it.signal.abort() }
        assertEquals(StopReason.ABORTED, provider.stream(stopped) {}.stopReason)
        assertTrue(factory.addresses.isEmpty())
        factory.reply = { _, _ -> }
        val query = request()
        val first = async { provider.stream(query) {} }
        val peer = async { provider.stream(request()) {} }
        val other = async { provider.stream(request("two")) {} }
        runCurrent()
        assertEquals(3, factory.sockets.size)
        query.signal.abort()
        assertEquals(StopReason.ABORTED, first.await().stopReason)
        assertTrue(peer.isActive)
        pool.close("one")
        assertEquals(StopReason.ABORTED, peer.await().stopReason)
        assertTrue(other.isActive)
        other.cancelAndJoin()
        assertTrue(factory.sockets.all { it.closed.size == 1 })
        factory.delayConnect = true
        val connecting = async { provider.stream(request()) {} }
        runCurrent()
        pool.close()
        assertEquals(StopReason.ABORTED, connecting.await().stopReason)
    }

    @Test
    fun transportFallbackIsScopedAndNeverReplaysAfterFirstEventOrProtocolFailure() = runTest {
        val factory = Factory()
        val pool = CodexWebSocketSessions(factory, backgroundScope)
        var fallback = 0
        val provider = CodexResponses(ChatHttpTransport { _, receive ->
            fallback++
            receive(200, flowOf(("data: " + message("fallback") + "\n\n").encodeToByteArray()))
        }, pool)
        try {
            factory.delayConnect = true
            assertEquals(StopReason.STOP, provider.stream(request()) {}.stopReason)
            assertEquals(StopReason.STOP, provider.stream(request()) {}.stopReason)
            assertEquals(1, factory.addresses.size)
            factory.delayConnect = false
            assertEquals(StopReason.STOP, provider.stream(request(identity = "other")) {}.stopReason)
            pool.resetStats()
            factory.reply = { socket, _ ->
                socket.events.trySend("""{"type":"response.created","response":{"id":"begun"}}""")
            }
            val timeout = provider.stream(request()) {}
            assertEquals(StopReason.ERROR, timeout.stopReason)
            assertEquals("WebSocket idle timeout after 1000ms", timeout.fields.string("errorMessage"))
            pool.resetStats()
            factory.reply = { socket, _ -> socket.events.trySend("broken $token") }
            val bad = provider.stream(request()) {}
            assertEquals(StopReason.ERROR, bad.stopReason)
            assertFalse(token in bad.fields.toString())
            factory.reply = { socket, _ -> socket.events.trySend(message("end")) }
            val observer = provider.stream(request(), {}, simple = false) { error("callback $token") }
            assertEquals(StopReason.ERROR, observer.stopReason)
            assertFalse(token in observer.fields.toString())
            assertFailsWith<IllegalStateException> { provider.stream(request()) { error("listener") } }
            assertEquals(2, fallback)
        } finally {
            pool.close()
        }
    }
}
