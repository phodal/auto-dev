package cc.unitmesh.autodev.coding.tools

import kotlin.io.encoding.Base64
import kotlin.test.*

class ReadMediaTest {
    private fun bitmap(
        width: Int = 1, height: Int = 1, offset: Int = 54, bits: Int = 24, palette: Int = 0
    ) = ByteArray(58).apply {
        fun word(start: Int, value: Int) {
            for (index in 0..3) this[start + index] = (value ushr (8 * index)).toByte()
        }
        this[0] = 'B'.code.toByte()
        this[1] = 'M'.code.toByte()
        word(2, size)
        word(10, offset)
        word(14, 40)
        word(18, width)
        word(22, height)
        this[26] = 1
        this[28] = bits.toByte()
        word(46, palette)
        this[56] = -1
    }

    @Test fun validatesDimensionsOffsetsAndPaletteBeforeConversion() {
        for (bad in listOf(
            bitmap(width = Int.MAX_VALUE), bitmap(height = Int.MIN_VALUE), bitmap(height = 0),
            bitmap(offset = Int.MAX_VALUE), bitmap(bits = 8, palette = Int.MAX_VALUE),
            bitmap(bits = 8, palette = 1), bitmap().copyOf(55)
        )) {
            for (resize in listOf(false, true)) {
                val result = processReadImage(bad, "image/bmp", autoResize = resize)
                assertFalse(result.ok)
                assertTrue(result.data.isEmpty())
            }
        }
    }

    @Test fun smallTopDownBitmapProducesAnInlinePng() {
        val image = processReadImage(bitmap(height = -1), "image/bmp")
        assertTrue(image.ok)
        assertEquals("image/png", image.mimeType)
        val encoded = Base64.decode(image.data)
        assertEquals("image/png", detectSupportedImageMimeType(encoded))
        assertContentEquals(byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1), encoded.copyOfRange(16, 24))
    }

    @Test fun smallFilesAvoidTheProbeAndLargeTextKeepsTheHostLimit() {
        assertFalse(exceedsReadImageLimit(64) { error("Unexpected second read") })
        assertFalse(exceedsReadImageLimit(Long.MAX_VALUE) { "notes".encodeToByteArray() })
        assertTrue(exceedsReadImageLimit(Long.MAX_VALUE) {
            assertEquals(IMAGE_SNIFF_BYTES, it)
            bitmap()
        })
    }
}
