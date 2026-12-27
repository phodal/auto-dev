package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.coding.tools.createReadTool
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.test.*

class JvmMediaReadTest {
    private val context = OperationContext("media-read", AbortSignal())

    // Same 1x1 PNG fixture as Pi coding-agent/test/tools.test.ts.
    private val png1x1 = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGNgYGD4DwABBAEAX+XDSwAAAABJRU5ErkJggg=="
    )
    private val fakeSecret = "needle=private-test-only"

    private fun inWorkspace(block: suspend (Path) -> Unit) = runBlocking {
        val root = Files.createTempDirectory("autodev-media-read").toRealPath()
        try {
            block(root)
        } finally {
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    private suspend fun AgentTool.read(path: String) = execute(
        context.callId, prepareArguments(buildJsonObject { put("path", path) }), context.signal
    ) {}

    private fun textOf(result: ToolResult) =
        result.content.map { it.jsonObject }.first { it["type"] == JsonPrimitive("text") }
            .getValue("text").jsonPrimitive.content

    @Test
    fun trustedPngBytesAreReadableWhileTextReadStillRejectsBinary() = inWorkspace { root ->
        Files.write(root.resolve("dot.txt"), png1x1)
        val files = JvmFileOperations(root)
        assertContentEquals(png1x1, files.readBytes("dot.txt", context))
        val binary = assertFailsWith<IllegalArgumentException> { files.read("dot.txt", context) }
        assertContains(binary.message.orEmpty(), "Binary data")

        val result = createReadTool(files).read("dot.txt")
        assertContains(textOf(result), "Read image file dot.txt [image/png]")
        val image = result.content.map { it.jsonObject }.single { it["type"] == JsonPrimitive("image") }
        assertEquals("image/png", image.getValue("mimeType").jsonPrimitive.content)
        assertTrue(image.getValue("data").jsonPrimitive.content.isNotEmpty())
        val structured = result.fields.getValue("structuredContent").jsonObject
        assertEquals("image", structured.getValue("type").jsonPrimitive.content)
        assertEquals("image/png", structured.getValue("mimeType").jsonPrimitive.content)
    }

    @Test
    fun fakeImageNameWithTextBytesStaysText() = inWorkspace { root ->
        val body = "definitely not a png"
        Files.writeString(root.resolve("not-an-image.png"), body)
        val files = JvmFileOperations(root)
        assertEquals(body, files.read("not-an-image.png", context))
        assertContentEquals(body.encodeToByteArray(), files.readBytes("not-an-image.png", context))
        val result = createReadTool(files).read("not-an-image.png")
        assertEquals(body, textOf(result))
        assertTrue(result.content.none { it.jsonObject["type"] == JsonPrimitive("image") })
    }

    @Test
    fun originalTextReadKeepsBomAndRejectsInvalidEncoding() = inWorkspace { root ->
        val text = "\uFEFFHello, world!\nLine 2\nLine 3"
        Files.writeString(root.resolve("notes.txt"), text)
        Files.write(root.resolve("broken.bin"), byteArrayOf(0x80.toByte(), 0x81.toByte()))
        val files = JvmFileOperations(root)
        assertEquals(text, files.read("notes.txt", context))
        assertContentEquals(text.encodeToByteArray(), files.readBytes("notes.txt", context))
        assertEquals(text, textOf(createReadTool(files).read("notes.txt")))
        assertFailsWith<CharacterCodingException> { files.read("broken.bin", context) }
        assertContentEquals(byteArrayOf(0x80.toByte(), 0x81.toByte()), files.readBytes("broken.bin", context))
    }

    @Test
    fun oversizedImageIsRejectedUsingItsHeaderBeforeReadingTheBody() = inWorkspace { root ->
        val path = root.resolve("large.data")
        Files.write(path, png1x1)
        java.io.RandomAccessFile(path.toFile(), "rw").use { it.setLength(20L * 1024 * 1024) }
        val failure = assertFailsWith<IllegalArgumentException> {
            JvmFileOperations(root).readBytes("large.data", context)
        }
        assertContains(failure.message.orEmpty(), "attachment byte limit")
    }

    @Test
    fun oversizedFilesAreRejectedForTextAndBytes() = inWorkspace { root ->
        Files.write(root.resolve("big.bin"), ByteArray(9) { 1 })
        val files = JvmFileOperations(root, maxBytes = 8)
        val textError = assertFailsWith<IllegalArgumentException> { files.read("big.bin", context) }
        val bytesError = assertFailsWith<IllegalArgumentException> { files.readBytes("big.bin", context) }
        assertContains(textError.message.orEmpty(), "byte limit")
        assertEquals(textError.message, bytesError.message)
        Files.write(root.resolve("fit.bin"), ByteArray(8) { 1 })
        assertEquals(8, files.readBytes("fit.bin", context).size)
    }

    @Test
    fun symbolicLinksAreRejectedForTextAndBytes() = inWorkspace { root ->
        val target = Files.writeString(root.resolve("real.txt"), "safe")
        Files.createSymbolicLink(root.resolve("alias.txt"), target.fileName)
        val files = JvmFileOperations(root)
        val textError = assertFailsWith<IllegalArgumentException> { files.read("alias.txt", context) }
        val bytesError = assertFailsWith<IllegalArgumentException> { files.readBytes("alias.txt", context) }
        assertContains(textError.message.orEmpty(), "Symbolic links")
        assertEquals(textError.message, bytesError.message)
        assertEquals("safe", files.read("real.txt", context))
    }

    @Test
    fun privateConfigIsDeniedWithoutLeakingContents() = inWorkspace { root ->
        Files.createDirectory(root.resolve("nested"))
        val files = JvmFileOperations(root)
        for (path in listOf("./.env", "nested/.ENV.local", "nested/.env.production")) {
            Files.writeString(root.resolve(path), fakeSecret)
            val textError = assertFailsWith<IllegalArgumentException> { files.read(path, context) }
            val bytesError = assertFailsWith<IllegalArgumentException> { files.readBytes(path, context) }
            assertEquals(textError.message, bytesError.message)
            assertFalse(textError.message.orEmpty().contains(fakeSecret))
            assertFalse(bytesError.message.orEmpty().contains(fakeSecret))
            assertEquals(fakeSecret, Files.readString(root.resolve(path)))
        }
        Files.writeString(root.resolve(".env.example"), "needle=public")
        assertEquals("needle=public", files.read(".env.example", context))
        assertContentEquals("needle=public".encodeToByteArray(), files.readBytes(".env.example", context))
    }
}
