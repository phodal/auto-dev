package cc.unitmesh.autodev.cli

import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import kotlin.test.*

class ExternalCommandTest {
    @Test fun helpAndBadArgumentsDoNotRequireModelCredentials() = runBlocking {
        val output = ByteArrayOutputStream()
        val error = ByteArrayOutputStream()
        suspend fun invoke(vararg args: String) = runCli(
            listOf("external", *args), emptyMap(), "".byteInputStream(), utf8Console(output), utf8Console(error),
        )
        assertEquals(0, invoke("--help"))
        assertContains(output.toString(Charsets.UTF_8), "send")
        assertEquals(2, invoke("codex", "open"))
        assertEquals(2, invoke("t3", "list"))
        assertContains(error.toString(Charsets.UTF_8), "AUTODEV_EXTERNAL_STATE")
    }
}
