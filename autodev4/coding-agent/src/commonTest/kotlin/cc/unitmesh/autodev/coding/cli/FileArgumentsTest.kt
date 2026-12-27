package cc.unitmesh.autodev.coding.cli

import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class FileArgumentsTest {
    private val tinyPng = Base64.decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg==",
    )

    private fun bitmap(): ByteArray = ByteArray(58).apply {
        fun word(start: Int, value: Int) {
            for (index in 0..3) this[start + index] = (value ushr (8 * index)).toByte()
        }
        this[0] = 'B'.code.toByte()
        this[1] = 'M'.code.toByte()
        word(2, size)
        word(10, 54)
        word(14, 40)
        word(18, 1)
        word(22, 1)
        this[26] = 1
        this[28] = 24
        this[56] = -1
    }

    @Test
    fun wrapsTextImagesAndSkipsEmptyFiles() {
        val result = processLoadedFileArguments(listOf(
            LoadedFileArgument("/tmp/notes.txt", "Hello, world!".encodeToByteArray()),
            LoadedFileArgument("/tmp/empty.txt", ByteArray(0)),
            LoadedFileArgument("/tmp/pixel.png", tinyPng),
        ))

        assertEquals(1, result.images.size)
        assertEquals(JsonPrimitive("image"), result.images[0]["type"])
        assertEquals(JsonPrimitive("image/png"), result.images[0]["mimeType"])
        assertTrue(result.text.contains("<file name=\"/tmp/notes.txt\">\nHello, world!\n</file>\n"))
        assertTrue(result.text.contains("<file name=\"/tmp/pixel.png\"></file>\n"))
        assertTrue(!result.text.contains("empty.txt"))
    }

    @Test
    fun stripsBomAndConvertsBitmapAttachments() {
        val bom = processLoadedFileArguments(listOf(
            LoadedFileArgument("/tmp/bom.txt", "\uFEFFTitle".encodeToByteArray()),
        ))
        assertEquals("<file name=\"/tmp/bom.txt\">\nTitle\n</file>\n", bom.text)

        val image = processLoadedFileArguments(listOf(LoadedFileArgument("/tmp/pixel.bmp", bitmap())))
        assertEquals(1, image.images.size)
        assertEquals(JsonPrimitive("image/png"), image.images[0]["mimeType"])
        assertTrue(image.text.contains("[Image converted from image/bmp to image/png.]"))
    }

    @Test
    fun keepsFailedImageMessagesWithoutAttachments() {
        val result = processLoadedFileArguments(
            listOf(LoadedFileArgument("/tmp/pixel.png", tinyPng)),
            processImage = { _, _, _ ->
                ProcessedFileImage(false, message = "[Image omitted: could not be resized below the inline image size limit.]")
            },
        )
        assertTrue(result.images.isEmpty())
        assertTrue(result.text.contains("Image omitted"))
    }

    @Test
    fun reportsMissingAndUnreadablePaths() {
        assertEquals("File not found: /tmp/missing.txt", missingFileMessage("/tmp/missing.txt"))
        assertEquals(
            "Could not read file /tmp/notes.txt: EACCES",
            unreadableFileMessage("/tmp/notes.txt", "EACCES"),
        )
    }

    @Test
    fun mergesStdinFileTextAndTheFirstCliMessage() {
        val image = JsonObject(mapOf("type" to JsonPrimitive("image"), "data" to JsonPrimitive("AA==")))
        val merged = buildInitialMessage(listOf("Explain it", "Second message"), "file\n", listOf(image), "stdin\n")
        assertEquals("stdin\nfile\nExplain it", merged.initialMessage)
        assertEquals(listOf(image), merged.initialImages)
        assertEquals(listOf("Second message"), merged.remainingMessages)

        val stdinOnly = buildInitialMessage(emptyList(), stdinContent = "README contents")
        assertEquals("README contents", stdinOnly.initialMessage)
        assertNull(buildInitialMessage(emptyList()).initialMessage)
    }
}
