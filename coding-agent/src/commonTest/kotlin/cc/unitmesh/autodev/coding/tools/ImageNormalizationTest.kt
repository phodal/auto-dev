package cc.unitmesh.autodev.coding.tools

import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class ImageNormalizationTest {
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

    private fun pngHeader(width: Int, height: Int): ByteArray {
        val out = ByteArray(24)
        byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a).copyInto(out)
        out[11] = 13
        "IHDR".forEachIndexed { index, char -> out[12 + index] = char.code.toByte() }
        fun write(at: Int, value: Int) {
            out[at] = (value ushr 24).toByte()
            out[at + 1] = (value ushr 16).toByte()
            out[at + 2] = (value ushr 8).toByte()
            out[at + 3] = value.toByte()
        }
        write(16, width)
        write(20, height)
        return out
    }

    private inner class FakeCodec(
        private val pngSize: Int = 40,
        private val jpegSize: Int = 12,
    ) : ImagePixelCodec {
        override fun decode(bytes: ByteArray): RgbaImage? {
            val size = imageSize(bytes, "image/png") ?: imageSize(bytes, "image/jpeg") ?: return null
            if (size.first <= 0 || size.second <= 0) return null
            return RgbaImage(size.first, size.second, ByteArray(size.first * size.second * 4) { 0x40 })
        }

        override fun resize(image: RgbaImage, width: Int, height: Int) =
            RgbaImage(width, height, ByteArray(width * height * 4) { 0x40 })

        override fun encodePng(image: RgbaImage) = pngHeader(image.width, image.height) + ByteArray(pngSize)

        override fun encodeJpeg(image: RgbaImage, quality: Int) =
            byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), quality.toByte()) + ByteArray(jpegSize)
    }

    @Test fun convertsBmpWhenAutoResizeIsDisabled() = runTest {
        val result = processImage(bitmap(), "image/bmp", ProcessImageOptions(autoResizeImages = false))
        assertTrue(result.ok)
        assertEquals("image/png", result.mimeType)
        assertTrue(result.hints.contains("[Image converted from image/bmp to image/png.]"))
        assertContentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47), Base64.decode(result.data).copyOf(4))
    }

    @Test fun convertsBmpBeforeAutoResize() = runTest {
        val result = processImage(bitmap(), "image/bmp")
        assertTrue(result.ok)
        assertEquals("image/png", result.mimeType)
        assertTrue(result.hints.contains("[Image converted from image/bmp to image/png.]"))
    }

    @Test fun keepsSupportedPngWithinLimitsWithoutCodec() = runTest {
        val result = processImage(tinyPng, "image/png")
        assertTrue(result.ok)
        assertEquals("image/png", result.mimeType)
        assertEquals(Base64.encode(tinyPng), result.data)
        assertTrue(result.hints.isEmpty())
    }

    @Test fun omitsUndecodablePngWhenResizeCannotRun() = runTest {
        val result = processImage("not-an-image".encodeToByteArray(), "image/png")
        assertFalse(result.ok)
        assertEquals("[Image omitted: could not be resized below the inline image size limit.]", result.message)
    }

    @Test fun oversizedPngNeedsCodecAndDoesNotCrash() = runTest {
        val oversized = pngHeader(2400, 4800)
        assertFalse(processImage(oversized, "image/png").ok)
        val resized = processImage(oversized, "image/png", codec = FakeCodec(pngSize = 8, jpegSize = 400))
        assertTrue(resized.ok)
        val size = imageSize(Base64.decode(resized.data), resized.mimeType) ?: imageSize(Base64.decode(resized.data), "image/png")
        assertTrue((size?.first ?: 0) in 1..2000)
        assertTrue((size?.second ?: 0) in 1..2000)
        assertTrue(resized.hints.any { it.contains("original 2400x4800") })
    }

    @Test fun prefersSmallerJpegWhenResizing() = runTest {
        val result = resizeImage(pngHeader(1200, 800), "image/png", ImageResizeOptions(maxWidth = 1000, maxHeight = 1000), FakeCodec(pngSize = 400, jpegSize = 20))
        assertEquals("image/jpeg", result?.mimeType)
        assertEquals(true, result?.wasResized)
        assertEquals(1000, result?.width)
    }

    @Test fun returnsNullWhenMaxBytesCannotBeMet() = runTest {
        assertNull(resizeImage(pngHeader(200, 200), "image/png", ImageResizeOptions(maxBytes = 1), FakeCodec()))
    }

    @Test fun formatDimensionNoteMatchesPiText() {
        assertEquals(
            "[Image: original 2000x1000, displayed at 1000x500. Multiply coordinates by 2.00 to map to original image.]",
            formatDimensionNote(ResizedImage("", "image/png", 2000, 1000, 1000, 500, true)),
        )
        assertNull(formatDimensionNote(ResizedImage("", "image/png", 2, 2, 2, 2, false)))
    }

    @Test fun toolResultsKeepOriginalArrayWhenNothingChanges() = runTest {
        val content = listOf(
            ToolResultImageBlock("text", text = "screenshot"),
            ToolResultImageBlock("image", data = Base64.encode(tinyPng), mimeType = "image/png"),
        )
        val textOnly = listOf(ToolResultImageBlock("text", text = "no images here"))
        assertFalse(normalizeToolResultImages(textOnly).changed)
        assertSame(textOnly, normalizeToolResultImages(textOnly).content)
        val normalized = normalizeToolResultImages(content)
        assertFalse(normalized.changed)
        assertSame(content, normalized.content)
    }

    @Test fun toolResultsResizeOversizedPngAndKeepUndecodableImages() = runTest {
        val oversized = listOf(ToolResultImageBlock("image", data = Base64.encode(pngHeader(2400, 4800)), mimeType = "image/png"))
        val resized = normalizeToolResultImages(oversized, codec = FakeCodec(pngSize = 8, jpegSize = 400))
        assertTrue(resized.changed)
        assertEquals(2, resized.content.size)
        assertEquals("image", resized.content[0].type)
        assertTrue(resized.content[1].text.contains("original 2400x4800"))

        val disabled = normalizeToolResultImages(oversized, ProcessImageOptions(autoResizeImages = false), FakeCodec())
        assertFalse(disabled.changed)
        assertSame(oversized, disabled.content)

        val undecodable = listOf(ToolResultImageBlock("image", data = "bm90LWFuLWltYWdl", mimeType = "image/png"))
        val kept = normalizeToolResultImages(undecodable, codec = FakeCodec())
        assertFalse(kept.changed)
        assertSame(undecodable, kept.content)
    }

    @Test fun toolResultsConvertBmpAndPreserveSurroundingText() = runTest {
        val bmp = listOf(ToolResultImageBlock("image", data = Base64.encode(bitmap()), mimeType = "image/bmp"))
        val converted = normalizeToolResultImages(bmp, ProcessImageOptions(autoResizeImages = false))
        assertTrue(converted.changed)
        assertEquals("image/png", converted.content[0].mimeType)
        assertEquals("[Image converted from image/bmp to image/png.]", converted.content[1].text)

        val ordered = listOf(
            ToolResultImageBlock("text", text = "before"),
            ToolResultImageBlock("image", data = Base64.encode(pngHeader(2400, 100)), mimeType = "image/png"),
            ToolResultImageBlock("text", text = "after"),
        )
        val normalized = normalizeToolResultImages(ordered, codec = FakeCodec(pngSize = 8, jpegSize = 400))
        assertEquals(listOf("text", "image", "text", "text"), normalized.content.map { it.type })
        assertEquals("before", normalized.content[0].text)
        assertEquals("after", normalized.content[3].text)
        assertNotSame(ordered, normalized.content)
    }

    @Test fun badPayloadsStayBoundedAndDoNotThrow() = runTest {
        val huge = ByteArray(16 * 1024 * 1024 + 1) { 1 }
        assertFalse(processImage(huge, "image/png").ok)
        assertNull(resizeImage(huge, "image/png", codec = FakeCodec()))
        assertFalse(processImage(ByteArray(0), "image/png").ok)
        val kept = normalizeToolResultImages(
            listOf(ToolResultImageBlock("image", data = "!!!!", mimeType = "image/png")),
        )
        assertFalse(kept.changed)
    }

    @Test fun convertToPngKeepsPngAndConvertsBmp() = runTest {
        val png = convertToPng(tinyPng, "image/png")
        assertEquals(Base64.encode(tinyPng), png?.first)
        val bmp = convertToPng(bitmap(), "image/bmp")
        assertEquals("image/png", bmp?.second)
        assertContentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47), Base64.decode(bmp!!.first).copyOf(4))
    }
}
