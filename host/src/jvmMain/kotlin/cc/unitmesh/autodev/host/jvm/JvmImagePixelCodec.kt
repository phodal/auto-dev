package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.coding.tools.ImagePixelCodec
import cc.unitmesh.autodev.coding.tools.MAX_READ_IMAGE_BYTES
import cc.unitmesh.autodev.coding.tools.RgbaImage
import cc.unitmesh.autodev.coding.tools.withinPixelBudget
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.coroutines.cancellation.CancellationException

/** Optional desktop codec. Uses JDK ImageIO only; callers own registration and wiring. */
class JvmImagePixelCodec : ImagePixelCodec {
    override fun decode(bytes: ByteArray): RgbaImage? = guarded { decodeBytes(bytes) }

    override fun resize(image: RgbaImage, width: Int, height: Int): RgbaImage? = guarded {
        val source = toBuffered(image) ?: return@guarded null
        if (pixelBytes(width, height) == null) return@guarded null
        fromBuffered(scale(source, width, height))
    }

    override fun encodePng(image: RgbaImage): ByteArray? = guarded {
        write(toBuffered(image) ?: return@guarded null, "png", null)
    }

    override fun encodeJpeg(image: RgbaImage, quality: Int): ByteArray? = guarded {
        val source = toBuffered(image) ?: return@guarded null
        write(toRgb(source), "jpeg", quality.coerceIn(1, 100) / 100f)
    }
}

private inline fun <T> guarded(block: () -> T?): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

private fun pixelBytes(width: Int, height: Int): Int? =
    if (withinPixelBudget(width, height)) width * height * 4 else null

private fun decodeBytes(bytes: ByteArray): RgbaImage? {
    if (bytes.isEmpty() || bytes.size > MAX_READ_IMAGE_BYTES) return null
    MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { input ->
        val readers = ImageIO.getImageReaders(input)
        if (!readers.hasNext()) return null
        val reader = readers.next()
        try {
            reader.setInput(input, true, true)
            val width = reader.getWidth(0)
            val height = reader.getHeight(0)
            if (pixelBytes(width, height) == null) return null
            val decoded = reader.read(0) ?: return null
            if (decoded.width != width || decoded.height != height) return null
            return fromBuffered(decoded)
        } finally {
            reader.dispose()
        }
    }
}

private fun toBuffered(image: RgbaImage): BufferedImage? {
    val expected = pixelBytes(image.width, image.height) ?: return null
    if (image.pixels.size != expected) return null
    val packed = IntArray(image.width * image.height)
    var src = 0
    for (i in packed.indices) {
        val r = image.pixels[src].toInt() and 0xff
        val g = image.pixels[src + 1].toInt() and 0xff
        val b = image.pixels[src + 2].toInt() and 0xff
        val a = image.pixels[src + 3].toInt() and 0xff
        packed[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        src += 4
    }
    return BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_ARGB).also {
        it.setRGB(0, 0, image.width, image.height, packed, 0, image.width)
    }
}

private fun fromBuffered(source: BufferedImage): RgbaImage? {
    val expected = pixelBytes(source.width, source.height) ?: return null
    val argb = if (source.type == BufferedImage.TYPE_INT_ARGB) source else {
        BufferedImage(source.width, source.height, BufferedImage.TYPE_INT_ARGB).also { dest ->
            val graphics = dest.createGraphics()
            try {
                graphics.drawImage(source, 0, 0, null)
            } finally {
                graphics.dispose()
            }
        }
    }
    val packed = IntArray(source.width * source.height)
    argb.getRGB(0, 0, source.width, source.height, packed, 0, source.width)
    val pixels = ByteArray(expected)
    var dest = 0
    for (value in packed) {
        pixels[dest] = (value shr 16).toByte()
        pixels[dest + 1] = (value shr 8).toByte()
        pixels[dest + 2] = value.toByte()
        pixels[dest + 3] = (value ushr 24).toByte()
        dest += 4
    }
    return RgbaImage(source.width, source.height, pixels)
}

private fun scale(source: BufferedImage, width: Int, height: Int): BufferedImage {
    if (source.width == width && source.height == height) return source
    val dest = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    val graphics = dest.createGraphics()
    try {
        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        graphics.drawImage(source, 0, 0, width, height, null)
    } finally {
        graphics.dispose()
    }
    return dest
}

private fun toRgb(source: BufferedImage): BufferedImage {
    val dest = BufferedImage(source.width, source.height, BufferedImage.TYPE_INT_RGB)
    val graphics = dest.createGraphics()
    try {
        graphics.color = Color.WHITE
        graphics.fillRect(0, 0, dest.width, dest.height)
        graphics.drawImage(source, 0, 0, null)
    } finally {
        graphics.dispose()
    }
    return dest
}

private fun write(image: BufferedImage, format: String, quality: Float?): ByteArray? {
    val writers = ImageIO.getImageWritersByFormatName(format)
    if (!writers.hasNext()) return null
    val writer = writers.next()
    val bytes = ByteArrayOutputStream()
    try {
        MemoryCacheImageOutputStream(bytes).use { output ->
            writer.output = output
            if (quality != null) {
                val param = writer.defaultWriteParam
                if (param.canWriteCompressed()) {
                    param.compressionMode = ImageWriteParam.MODE_EXPLICIT
                    param.compressionQuality = quality
                }
                writer.write(null, IIOImage(image, null, null), param)
            } else {
                writer.write(image)
            }
            output.flush()
        }
    } finally {
        writer.dispose()
    }
    return bytes.toByteArray().takeIf { it.isNotEmpty() && it.size <= MAX_READ_IMAGE_BYTES }
}
