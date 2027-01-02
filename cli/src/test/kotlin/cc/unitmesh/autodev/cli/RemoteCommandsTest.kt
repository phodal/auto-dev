package cc.unitmesh.autodev.cli

import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.*

class RemoteCommandsTest {
    @Test fun remoteCommandsRejectMixedActionsAndServerCapabilityOverrides() {
        for (value in listOf("attach", "attach ../bad", "attach main --json", "attach main --request-id key",
            "attach main --send hi --deny id", "attach main --status ../id", "pair --server http://localhost --json",
            "server --allow-write", "server --plugins anything", "server --allow-shell", "server --port 65536",
            "server --approval --approval", "sessions --create other/project", "sessions --create _review",
            "attach review-", "attach _", "attach main --status .unsafe", "attach main --deny bad-",
            "attach main --approve ${"a".repeat(129)}", "sessions --create ${"a".repeat(65)}")) {
            assertFailsWith<IllegalArgumentException>(value) { RemoteArguments(value.split(' ')) }
        }
        assertEquals("--once", RemoteArguments(listOf("attach", "main", "--once")).action)
        assertEquals("review.1", RemoteArguments(listOf("attach", "main", "--status", "review.1"))["--status"])
        assertEquals("test.01", RemoteArguments(listOf("attach", "test.01")).session)
        assertEquals(18080, RemoteArguments(listOf("server")).port)
    }

    @Test fun originsSupportTlsAndLoopbackTunnelsOnly() {
        for (value in listOf("https://example.test", "http://127.0.0.1:18080", "http://localhost:28080", "http://[::1]:8080")) {
            assertEquals(value, checkedOrigin("$value/"))
        }
        for (value in listOf("http://example.test", "https://u:p@example.test", "https://example.test?code=x",
            "https://example.test/service", "https://example.test#x", "http://localhost:123456", "bad")) {
            assertFailsWith<IllegalArgumentException> { checkedOrigin(value) }
        }
    }

    @Test fun privateStateAndInvalidFilesDoNotEchoCredentials() = runBlocking {
        val root = Files.createTempDirectory("remote-private")
        try {
            val state = RemoteState(root)
            val privateValue = "private-fixture-never-echo"
            state.save(state.device, "http://localhost:28080", "a".repeat(43))
            if ("posix" in root.fileSystem.supportedFileAttributeViews()) {
                Files.setPosixFilePermissions(state.device, PosixFilePermissions.fromString("rw-r--r--"))
                assertFailsWith<IllegalArgumentException> { state.connect() }
                Files.setPosixFilePermissions(state.device, PosixFilePermissions.fromString("rw-------"))
            }
            Files.writeString(state.device, "{\"token\":\"$privateValue")
            val buf = ByteArrayOutputStream()
            val stream = utf8Console(buf)
            assertEquals(2, runCli(listOf("sessions", "--state-dir", root.toString()), emptyMap(),
                "".byteInputStream(), stream, stream))
            assertFalse(buf.toString(Charsets.UTF_8).contains(privateValue))
        } finally { root.toFile().deleteRecursively() }
    }
}
