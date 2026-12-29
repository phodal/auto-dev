package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.coding.tools.ImageResizeOptions
import cc.unitmesh.autodev.coding.tools.RgbaImage
import cc.unitmesh.autodev.coding.tools.convertToPng
import cc.unitmesh.autodev.coding.tools.processImage
import cc.unitmesh.autodev.coding.tools.resizeImage
import kotlinx.coroutines.test.runTest
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JvmImagePixelCodecTest {
    private val codec = JvmImagePixelCodec()

    @Test
    fun pngAndJpegRoundTripFromJdkImages() = runTest {
        val png = jdkImage(4, 3, BufferedImage.TYPE_INT_ARGB, "png") { x, y ->
            (0xff shl 24) or (x * 40 shl 16) or (y * 50 shl 8) or 90
        }
        val decodedPng = assertNotNull(codec.decode(png))
        assertEquals(4, decodedPng.width)
        assertEquals(3, decodedPng.height)
        assertEquals(0xff, decodedPng.pixels[3].toInt() and 0xff)
        val encodedPng = assertNotNull(codec.encodePng(decodedPng))
        assertContentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47), encodedPng.copyOf(4))
        val again = assertNotNull(codec.decode(encodedPng))
        assertContentEquals(decodedPng.pixels, again.pixels)

        val jpeg = jdkImage(8, 6, BufferedImage.TYPE_INT_RGB, "jpeg") { x, y ->
            (x * 20 shl 16) or (y * 30 shl 8) or 40
        }
        val decodedJpeg = assertNotNull(codec.decode(jpeg))
        assertEquals(8, decodedJpeg.width)
        assertEquals(6, decodedJpeg.height)
        val encodedJpeg = assertNotNull(codec.encodeJpeg(decodedJpeg, 80))
        assertEquals(0xff, encodedJpeg[0].toInt() and 0xff)
        assertEquals(0xd8, encodedJpeg[1].toInt() and 0xff)
        val jpegAgain = assertNotNull(codec.decode(encodedJpeg))
        assertEquals(8, jpegAgain.width)
        assertEquals(6, jpegAgain.height)
    }

    @Test
    fun transparentPngKeepsAlphaAndJpegFlattensOnWhite() = runTest {
        val pixels = ByteArray(16 * 16 * 4)
        for (i in pixels.indices step 4) {
            pixels[i] = 255.toByte()
            pixels[i + 3] = if (i < pixels.size / 2) 0 else 128.toByte()
        }
        val image = RgbaImage(16, 16, pixels)
        val png = assertNotNull(codec.decode(assertNotNull(codec.encodePng(image))))
        assertEquals(0, png.pixels[3].toInt() and 0xff)
        assertEquals(128, png.pixels[png.pixels.size - 1].toInt() and 0xff)
        val jpeg = assertNotNull(codec.decode(assertNotNull(codec.encodeJpeg(image, 90))))
        val sample = (0 * 16 + 8) * 4
        assertEquals(255, jpeg.pixels[3].toInt() and 0xff)
        assertTrue((jpeg.pixels[sample].toInt() and 0xff) > 200)
        assertTrue((jpeg.pixels[sample + 1].toInt() and 0xff) > 200)
        assertTrue((jpeg.pixels[sample + 2].toInt() and 0xff) > 200)
    }

    @Test
    fun jpegQualityAndResizeFollowPixelBudget() = runTest {
        val photo = photoLike(400, 300)
        val high = assertNotNull(codec.encodeJpeg(photo, 80))
        val low = assertNotNull(codec.encodeJpeg(photo, 40))
        assertTrue(low.size < high.size)
        val resized = assertNotNull(codec.resize(photo, 50, 40))
        assertEquals(50, resized.width)
        assertEquals(40, resized.height)
        assertEquals(50 * 40 * 4, resized.pixels.size)
        assertNull(codec.resize(photo, 20000, 10))
        assertNull(codec.decode(pngHeader(20000, 20000)))
        assertNull(codec.decode(pngHeader(8000, 8000)))
        assertNull(codec.decode("not-an-image".encodeToByteArray()))
        assertNull(codec.decode(ByteArray(16 * 1024 * 1024 + 1)))
    }

    @Test
    fun publicNormalizationUsesCodecWithoutChangingImageIoCache() = runTest {
        val cache = ImageIO.getUseCache()
        val directory = ImageIO.getCacheDirectory()
        val jpeg = jdkImage(2, 2, BufferedImage.TYPE_INT_RGB, "jpeg") { _, _ -> 0x336699 }
        val converted = assertNotNull(convertToPng(jpeg, "image/jpeg", codec))
        assertEquals("image/png", converted.second)
        val png = java.util.Base64.getDecoder().decode(converted.first)
        assertContentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47), png.copyOf(4))

        val large = jdkImage(100, 100, BufferedImage.TYPE_INT_RGB, "png") { x, y ->
            (x * 2 shl 16) or (y * 2 shl 8) or 80
        }
        val original = large.copyOf()
        val resized = assertNotNull(
            resizeImage(large, "image/png", ImageResizeOptions(maxWidth = 50, maxHeight = 50), codec),
        )
        assertContentEquals(original, large)
        assertTrue(resized.wasResized)
        assertEquals(100, resized.originalWidth)
        assertTrue(resized.width <= 50 && resized.height <= 50)
        val shown = assertNotNull(codec.decode(java.util.Base64.getDecoder().decode(resized.data)))
        assertEquals(resized.width, shown.width)
        assertEquals(resized.height, shown.height)

        val photo = assertNotNull(codec.encodeJpeg(photoLike(1200, 800), 85))
        val picked = assertNotNull(
            resizeImage(photo, "image/jpeg", ImageResizeOptions(maxWidth = 1000, maxHeight = 1000), codec),
        )
        assertTrue(picked.wasResized)
        assertEquals("image/jpeg", picked.mimeType)
        assertEquals(1000, picked.width)

        val processed = processImage(large, "image/png", codec = codec)
        assertTrue(processed.ok)
        assertNull(resizeImage(large, "image/png", ImageResizeOptions(maxBytes = 1), codec))
        assertEquals(cache, ImageIO.getUseCache())
        assertEquals(directory, ImageIO.getCacheDirectory())
    }

    private fun photoLike(width: Int, height: Int): RgbaImage {
        val pixels = ByteArray(width * height * 4)
        var seed = 1
        var i = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                seed = (seed * 1103515245 + 12345) and 0x7fffffff
                val noise = seed % 6
                pixels[i] = ((x * 200 / width) + noise).toByte()
                pixels[i + 1] = ((y * 200 / height) + noise).toByte()
                pixels[i + 2] = (128 + (kotlin.math.sin(x / 30.0) * 60).toInt() + noise).toByte()
                pixels[i + 3] = 0xff.toByte()
                i += 4
            }
        }
        return RgbaImage(width, height, pixels)
    }

    private fun jdkImage(width: Int, height: Int, type: Int, format: String, color: (Int, Int) -> Int): ByteArray {
        val image = BufferedImage(width, height, type)
        for (y in 0 until height) for (x in 0 until width) image.setRGB(x, y, color(x, y))
        val out = ByteArrayOutputStream()
        assertTrue(ImageIO.write(image, format, out))
        return out.toByteArray()
    }

    private fun pngHeader(width: Int, height: Int): ByteArray {
        val ihdr = ByteBuffer.allocate(13).putInt(width).putInt(height)
            .put(8).put(6).put(0).put(0).put(0).array()
        val type = "IHDR".encodeToByteArray()
        val crc = CRC32().apply { update(type); update(ihdr) }.value.toInt()
        return ByteBuffer.allocate(33)
            .put(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))
            .putInt(13).put(type).put(ihdr).putInt(crc)
            .array()
    }
}
