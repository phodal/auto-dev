package cc.unitmesh.autodev.cli

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class CliConsoleTest {
    @Test
    fun `utf8 console writes Chinese as UTF-8 bytes`() {
        val bytes = ByteArrayOutputStream()
        utf8Console(bytes).use { stream ->
            stream.print("用法")
            stream.flush()
        }
        assertEquals("用法", bytes.toString(Charsets.UTF_8))
        assertFalse(bytes.toByteArray().contentEquals("??".toByteArray()))
    }

    @Test
    fun `stdin prompt is decoded as UTF-8`() {
        val prompt = "中文提示词"
        val arguments = Arguments(listOf("-"), ByteArrayInputStream(prompt.toByteArray(Charsets.UTF_8)))
        assertEquals(prompt, arguments.prompt)
    }
}
