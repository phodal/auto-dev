package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.*

/** A loopback WebSocket peer verifies the JDK handshake, masking, fragmentation and normal close. */
class CodexWebSocketJdkTest {
    @Test
    fun reusesASingleConnectionAndReleasesItOnExplicitClose() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 10_000
            val peer = async(Dispatchers.IO) {
                server.accept().use { client ->
                    client.soTimeout = 10_000
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    val lines = input.header().split("\r\n")
                    assertEquals("GET /test/codex/responses HTTP/1.1", lines.first())
                    val headers = lines.drop(1).filter { ':' in it }.associate {
                        it.substringBefore(':').lowercase() to it.substringAfter(':').trim()
                    }
                    assertEquals("Bearer local-only", headers["authorization"])
                    assertEquals("account", headers["chatgpt-account-id"])
                    assertEquals("AutoDev/3", headers["user-agent"])
                    assertEquals("session", headers["session-id"])
                    val challenge = headers.getValue("sec-websocket-key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
                    val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(challenge.toByteArray()))
                    output.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray())
                    repeat(2) { turn ->
                        val text = input.frame(1).decodeToString()
                        assertFalse("local-only" in text)
                        val body = Json.parseToJsonElement(text).jsonObject
                        assertEquals("response.create", body.string("type"))
                        assertEquals(if (turn == 0) null else "r0", body.string("previous_response_id"))
                        assertEquals(1, body.objects("input").size)
                        val event = """{"type":"response.completed","response":{"id":"r$turn","status":"completed","usage":{"total_tokens":3}}}"""
                        output.frame(if (turn == 0) 1 else 2, event.take(8))
                        output.frame(128, event.drop(8))
                    }
                    val closed = input.frame(8)
                    assertContentEquals(byteArrayOf(3, -24), closed.copyOfRange(0, 2))
                }
            }
            val pool = CodexWebSocketSessions(JdkCodexWebSocketFactory())
            try {
                val provider = CodexResponses(ChatHttpTransport { _, _ -> fail("Unexpected SSE fallback") }, pool)
                val request = ModelRequest(
                    Model(buildJsonObject {
                        put("provider", "local")
                        put("id", "test")
                        put("api", "openai-codex-responses")
                        put("baseUrl", "http://127.0.0.1:${server.localPort}/test")
                    }), listOf(Message.user("first")), AbortSignal(), sessionId = "session", options = buildJsonObject {
                        put("apiKey", "local-only")
                        put("accountId", "account")
                        put("transport", "websocket-cached")
                    }
                )
                withTimeout(10_000) {
                    val first = provider.stream(request) {}
                    assertEquals(StopReason.STOP, first.stopReason)
                    val messages = request.messages + first + Message.user("then")
                    val next = provider.stream(request.copy(messages = messages)) {}
                    assertEquals(StopReason.STOP, next.stopReason)
                    assertEquals("1", pool.stats("session")?.string("deltaRequests"))
                    pool.close("session")
                    peer.await()
                }
            } finally {
                pool.close()
            }
        }
    }

    private fun DataInputStream.header(): String {
        val text = StringBuilder()
        while (!text.endsWith("\r\n\r\n")) {
            check(text.length < 16_384)
            text.append(readUnsignedByte().toChar())
        }
        return text.toString()
    }

    private fun DataInputStream.frame(opcode: Int): ByteArray {
        assertEquals(128 or opcode, readUnsignedByte())
        val length = readUnsignedByte()
        check(length in 128..254)
        val size = if (length == 254) readUnsignedShort() else length and 127
        val mask = readNBytes(4)
        return ByteArray(size) { (readUnsignedByte() xor mask[it % 4].toInt()).toByte() }
    }

    private fun OutputStream.frame(first: Int, text: String) {
        val bytes = text.encodeToByteArray()
        check(bytes.size < 126)
        write(first)
        write(bytes.size)
        write(bytes)
        flush()
    }
}
