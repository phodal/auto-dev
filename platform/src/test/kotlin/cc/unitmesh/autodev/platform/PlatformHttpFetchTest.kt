package cc.unitmesh.autodev.platform

import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

class PlatformHttpFetchTest {
    @Test fun postDoesNotRetryAfterRequestWriteStarts() {
        val hits = AtomicInteger()
        val sockets = mutableListOf<ServerSocket>()
        val ipv4 = ServerSocket()
        ipv4.reuseAddress = true
        ipv4.bind(InetSocketAddress("127.0.0.1", 0))
        sockets += ipv4
        val port = ipv4.localPort
        runCatching {
            val ipv6 = ServerSocket()
            ipv6.reuseAddress = true
            ipv6.bind(InetSocketAddress("::1", port))
            sockets += ipv6
        }
        sockets.forEach { server ->
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val client = runCatching { server.accept() }.getOrNull() ?: break
                    hits.incrementAndGet()
                    runCatching { client.getInputStream().read(ByteArray(8192)) }
                    // Reset after the POST body is accepted so the client fails while reading the response.
                    client.setSoLinger(true, 0)
                    client.close()
                }
            }
        }
        try {
            val addresses = InetAddress.getAllByName("localhost").size
            assertFails {
                runBlocking {
                    HttpFetch(allowPrivate = true).exchange(
                        "POST",
                        "http://localhost:$port/hook",
                        mapOf("Content-Type" to "application/json"),
                        """{"text":"once"}""",
                        allowPrivate = true,
                    )
                }
            }
            Thread.sleep(200)
            assertEquals(1, hits.get(), "POST must not be replayed after the request write starts; localhost addresses=$addresses")
        } finally {
            sockets.forEach { it.close() }
        }
    }
}
