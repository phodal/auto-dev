package cc.unitmesh.autodev.coding.tools

import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64

data class ImageResizeOptions(
    val maxWidth: Int = 2000,
    val maxHeight: Int = 2000,
    val maxBytes: Int = 4_718_592,
    val jpegQuality: Int = 80,
)

data class ProcessImageOptions(
    val autoResizeImages: Boolean = true,
    val resizeOptions: ImageResizeOptions = ImageResizeOptions(),
)

data class ProcessImageResult(
    val ok: Boolean,
    val data: String = "",
    val mimeType: String = "",
    val hints: List<String> = emptyList(),
    val message: String = "",
)

data class ResizedImage(
    val data: String,
    val mimeType: String,
    val originalWidth: Int,
    val originalHeight: Int,
    val width: Int,
    val height: Int,
    val wasResized: Boolean,
)

data class ToolResultImageBlock(
    val type: String,
    val text: String = "",
    val data: String = "",
    val mimeType: String = "",
)

data class NormalizedToolResultImages(
    val changed: Boolean,
    val content: List<ToolResultImageBlock>,
    val sourceIndex: List<Int> = emptyList(),
)

class RgbaImage(val width: Int, val height: Int, val pixels: ByteArray)

/** Host pixel codec. Kotlin owns format, limits, candidate selection, hints and order. */
interface ImagePixelCodec {
    fun decode(bytes: ByteArray): RgbaImage? = null
    fun resize(image: RgbaImage, width: Int, height: Int): RgbaImage? = null
    fun encodePng(image: RgbaImage): ByteArray? = null
    fun encodeJpeg(image: RgbaImage, quality: Int): ByteArray? = null
}

private const val OMIT_CONVERT = "[Image omitted: could not be converted to a supported inline image format.]"
private const val OMIT_RESIZE = "[Image omitted: could not be resized below the inline image size limit.]"

fun processImage(
    bytes: ByteArray,
    mimeType: String,
    options: ProcessImageOptions = ProcessImageOptions(),
    codec: ImagePixelCodec? = null,
): ProcessImageResult {
    val normalized = normalizeImage(bytes, mimeType, codec) ?: return ProcessImageResult(false, message = OMIT_CONVERT)
    if (!options.autoResizeImages) {
        return ProcessImageResult(
            true, encodeBase64(normalized.bytes), normalized.mimeType,
            conversionHints(normalized.convertedFrom, normalized.mimeType),
        )
    }
    val resized = resizeImage(normalized.bytes, normalized.mimeType, options.resizeOptions, codec)
        ?: return ProcessImageResult(false, message = OMIT_RESIZE)
    val hints = conversionHints(normalized.convertedFrom, resized.mimeType).toMutableList()
    formatDimensionNote(resized)?.let(hints::add)
    return ProcessImageResult(true, resized.data, resized.mimeType, hints)
}

fun resizeImage(
    bytes: ByteArray,
    mimeType: String,
    options: ImageResizeOptions = ImageResizeOptions(),
    codec: ImagePixelCodec? = null,
): ResizedImage? {
    if (bytes.isEmpty() || bytes.size > MAX_READ_IMAGE_BYTES) return null
    val opts = sanitize(options)
    val encodedSize = base64Size(bytes.size)
    val header = orientedHeaderSize(bytes, mimeType)
    if (header != null && !withinPixelBudget(header.first, header.second)) return null
    if (codec == null) {
        val size = header ?: return null
        if (size.first <= opts.maxWidth && size.second <= opts.maxHeight && encodedSize < opts.maxBytes) {
            return ResizedImage(encodeBase64(bytes), mimeType, size.first, size.second, size.first, size.second, false)
        }
        return null
    }
    val decoded = decodeOriented(bytes, codec) ?: return null
    if (decoded.width <= opts.maxWidth && decoded.height <= opts.maxHeight && encodedSize < opts.maxBytes) {
        return ResizedImage(
            encodeBase64(bytes), mimeType, decoded.width, decoded.height, decoded.width, decoded.height, false,
        )
    }
    return shrinkToLimits(decoded, opts, codec)
}

fun normalizeToolResultImages(
    content: List<ToolResultImageBlock>,
    options: ProcessImageOptions = ProcessImageOptions(),
    codec: ImagePixelCodec? = null,
): NormalizedToolResultImages {
    if (content.none { it.type == "image" }) return NormalizedToolResultImages(false, content)
    val normalized = mutableListOf<ToolResultImageBlock>()
    val sourceIndex = mutableListOf<Int>()
    var changed = false
    for ((index, block) in content.withIndex()) {
        if (block.type != "image") {
            normalized += block
            sourceIndex += index
            continue
        }
        val processed = processImage(decodeBase64(block.data) ?: ByteArray(0), block.mimeType, options, codec)
        if (!processed.ok || (
                processed.data == block.data && processed.mimeType == block.mimeType && processed.hints.isEmpty()
            )
        ) {
            // Keep the original tool image when conversion or resize cannot run.
            normalized += block
            sourceIndex += index
            continue
        }
        normalized += ToolResultImageBlock("image", data = processed.data, mimeType = processed.mimeType)
        sourceIndex += -1
        if (processed.hints.isNotEmpty()) {
            normalized += ToolResultImageBlock("text", text = processed.hints.joinToString("\n"))
            sourceIndex += -1
        }
        changed = true
    }
    return if (changed) NormalizedToolResultImages(true, normalized, sourceIndex)
    else NormalizedToolResultImages(false, content)
}

fun convertToPng(
    bytes: ByteArray,
    mimeType: String,
    codec: ImagePixelCodec? = null,
): Pair<String, String>? {
    if (bytes.isEmpty() || bytes.size > MAX_READ_IMAGE_BYTES) return null
    val header = orientedHeaderSize(bytes, normalizeSupportedImageMimeType(mimeType) ?: baseMimeType(mimeType))
    if (header != null && !withinPixelBudget(header.first, header.second)) return null
    if (baseMimeType(mimeType) == "image/png") return encodeBase64(bytes) to "image/png"
    val normalized = normalizeImage(bytes, mimeType, codec) ?: return null
    if (normalized.mimeType == "image/png") return encodeBase64(normalized.bytes) to "image/png"
    val image = decodeOriented(bytes, codec ?: return null) ?: return null
    val png = safeBytes { codec.encodePng(image) } ?: return null
    return encodeBase64(png) to "image/png"
}

fun formatDimensionNote(result: ResizedImage): String? {
    if (!result.wasResized) return null
    val scale = result.originalWidth.toDouble() / result.width.coerceAtLeast(1)
    return "[Image: original ${result.originalWidth}x${result.originalHeight}, displayed at ${result.width}x${result.height}. Multiply coordinates by ${fixed2(scale)} to map to original image.]"
}

internal fun normalizeSupportedImageMimeType(mimeType: String): String? = when (baseMimeType(mimeType)) {
    "image/png" -> "image/png"
    "image/jpeg", "image/jpg" -> "image/jpeg"
    "image/gif" -> "image/gif"
    "image/webp" -> "image/webp"
    else -> null
}

private data class NormalizedImage(val bytes: ByteArray, val mimeType: String, val convertedFrom: String? = null)

private fun normalizeImage(bytes: ByteArray, mimeType: String, codec: ImagePixelCodec?): NormalizedImage? {
    if (bytes.isEmpty() || bytes.size > MAX_READ_IMAGE_BYTES) return null
    val supported = normalizeSupportedImageMimeType(mimeType)
    if (supported != null) return NormalizedImage(bytes, supported)
    val base = baseMimeType(mimeType)
    if (base == "image/bmp" || base == "image/x-ms-bmp") {
        bmpToPng(bytes)?.let { return NormalizedImage(it, "image/png", "image/bmp") }
    }
    val png = convertWithCodec(bytes, codec) ?: return null
    return NormalizedImage(png, "image/png", base)
}

private fun convertWithCodec(bytes: ByteArray, codec: ImagePixelCodec?): ByteArray? {
    val image = decodeOriented(bytes, codec ?: return null) ?: return null
    return safeBytes { codec.encodePng(image) }
}

private fun decodeOriented(bytes: ByteArray, codec: ImagePixelCodec): RgbaImage? {
    val detected = detectSupportedImageMimeType(sniffBytes(bytes)) ?: return null
    val (width, height) = imageSize(bytes, detected) ?: return null
    if (!withinPixelBudget(width, height)) return null
    val decoded = safeImage { codec.decode(bytes) } ?: return null
    if (!validRgba(decoded)) return null
    val oriented = applyOrientation(decoded, exifOrientation(bytes))
    return if (validRgba(oriented)) oriented else null
}

private fun shrinkToLimits(image: RgbaImage, options: ImageResizeOptions, codec: ImagePixelCodec): ResizedImage? {
    var targetWidth = image.width
    var targetHeight = image.height
    if (targetWidth > options.maxWidth) {
        targetHeight = jsRound(targetHeight.toDouble() * options.maxWidth / targetWidth)
        targetWidth = options.maxWidth
    }
    if (targetHeight > options.maxHeight) {
        targetWidth = jsRound(targetWidth.toDouble() * options.maxHeight / targetHeight)
        targetHeight = options.maxHeight
    }
    val qualities = linkedSetOf(options.jpegQuality, 85, 70, 55, 40).filter { it in 1..100 }
    var currentWidth = targetWidth.coerceAtLeast(1)
    var currentHeight = targetHeight.coerceAtLeast(1)
    while (true) {
        val frame = if (currentWidth == image.width && currentHeight == image.height) image
        else safeImage { codec.resize(image, currentWidth, currentHeight) } ?: return null
        if (!validRgba(frame) || frame.width != currentWidth || frame.height != currentHeight) return null
        val png = safeBytes { codec.encodePng(frame) }
        val jpeg = safeBytes { codec.encodeJpeg(frame, qualities.first()) }
        // Compare base64 lengths without retaining several large encoded strings.
        fun result(bytes: ByteArray, type: String) = ResizedImage(
            encodeBase64(bytes), type, image.width, image.height, currentWidth, currentHeight, true,
        )
        val pngSize = png?.let { base64Size(it.size) } ?: Int.MAX_VALUE
        val jpegSize = jpeg?.let { base64Size(it.size) } ?: Int.MAX_VALUE
        if (png != null && pngSize <= jpegSize && pngSize < options.maxBytes) return result(png, "image/png")
        if (jpeg != null && jpegSize < options.maxBytes) return result(jpeg, "image/jpeg")
        for (quality in qualities.drop(1)) {
            val smaller = safeBytes { codec.encodeJpeg(frame, quality) } ?: continue
            if (base64Size(smaller.size) < options.maxBytes) return result(smaller, "image/jpeg")
        }
        if (currentWidth == 1 && currentHeight == 1) break
        val nextWidth = if (currentWidth == 1) 1 else maxOf(1, currentWidth * 3 / 4)
        val nextHeight = if (currentHeight == 1) 1 else maxOf(1, currentHeight * 3 / 4)
        if (nextWidth == currentWidth && nextHeight == currentHeight) break
        currentWidth = nextWidth
        currentHeight = nextHeight
    }
    return null
}

private fun conversionHints(from: String?, to: String): List<String> {
    if (from.isNullOrEmpty() || from == to) return emptyList()
    return listOf("[Image converted from $from to $to.]")
}

private fun orientedHeaderSize(bytes: ByteArray, mimeType: String): Pair<Int, Int>? {
    val size = imageSize(bytes, mimeType) ?: imageSize(bytes, normalizeSupportedImageMimeType(mimeType) ?: "")
        ?: return null
    if (size.first <= 0 || size.second <= 0) return null
    return if (exifOrientation(bytes) in 5..8) size.second to size.first else size
}

private fun sanitize(options: ImageResizeOptions) = ImageResizeOptions(
    maxWidth = options.maxWidth.coerceAtLeast(1),
    maxHeight = options.maxHeight.coerceAtLeast(1),
    maxBytes = options.maxBytes.coerceAtLeast(1),
    jpegQuality = options.jpegQuality.coerceIn(1, 100),
)

fun withinPixelBudget(width: Int, height: Int) =
    width in 1..MAX_SHARED_IMAGE_EDGE && height in 1..MAX_SHARED_IMAGE_EDGE &&
        width.toLong() * height.toLong() <= MAX_SHARED_IMAGE_PIXELS

private fun validRgba(image: RgbaImage): Boolean {
    if (!withinPixelBudget(image.width, image.height)) return false
    val expected = image.width.toLong() * image.height.toLong() * 4L
    return expected == image.pixels.size.toLong()
}

private fun applyOrientation(image: RgbaImage, orientation: Int): RgbaImage {
    if (orientation <= 1 || orientation > 8) return image
    val swap = orientation in 5..8
    val width = if (swap) image.height else image.width
    val height = if (swap) image.width else image.height
    val out = ByteArray(width * height * 4)
    for (y in 0 until image.height) {
        for (x in 0 until image.width) {
            val (dx, dy) = when (orientation) {
                2 -> image.width - 1 - x to y
                3 -> image.width - 1 - x to image.height - 1 - y
                4 -> x to image.height - 1 - y
                5 -> y to x
                6 -> image.height - 1 - y to x
                7 -> image.height - 1 - y to image.width - 1 - x
                else -> y to image.width - 1 - x
            }
            val src = (y * image.width + x) * 4
            val dest = (dy * width + dx) * 4
            image.pixels.copyInto(out, dest, src, src + 4)
        }
    }
    return RgbaImage(width, height, out)
}

private fun exifOrientation(bytes: ByteArray): Int {
    val tiff = when {
        bytes.size >= 2 && bytes.u8(0) == 0xff && bytes.u8(1) == 0xd8 -> jpegTiffOffset(bytes)
        bytes.size >= 12 && startsWithAscii(bytes, 0, "RIFF") && startsWithAscii(bytes, 8, "WEBP") -> webpTiffOffset(bytes)
        else -> -1
    }
    return if (tiff < 0) 1 else readOrientation(bytes, tiff)
}

private fun jpegTiffOffset(bytes: ByteArray): Int {
    var offset = 2
    while (offset < bytes.size - 1) {
        if (bytes.u8(offset) != 0xff) return -1
        val marker = bytes.u8(offset + 1)
        if (marker == 0xff) {
            offset++
            continue
        }
        if (marker == 0xe1) {
            if (offset + 4 >= bytes.size) return -1
            val start = offset + 4
            if (start + 6 > bytes.size) return -1
            if (hasExifHeader(bytes, start)) return start + 6
        }
        if (offset + 4 > bytes.size) return -1
        val length = bytes.u16be(offset + 2)
        if (length < 2) return -1
        offset += 2 + length
    }
    return -1
}

private fun webpTiffOffset(bytes: ByteArray): Int {
    var offset = 12
    while (offset + 8 <= bytes.size) {
        val size = bytes.u32le(offset + 4)
        val data = offset + 8
        if (startsWithAscii(bytes, offset, "EXIF")) {
            if (size < 0 || data.toLong() + size.toLong() > bytes.size) return -1
            return if (size >= 6 && hasExifHeader(bytes, data)) data + 6 else data
        }
        val next = data.toLong() + size.toLong() + (size and 1)
        if (next <= offset || next > bytes.size) return -1
        offset = next.toInt()
    }
    return -1
}

private fun readOrientation(bytes: ByteArray, tiff: Int): Int {
    if (tiff + 8 > bytes.size) return 1
    val le = bytes.u8(tiff) == 0x49 && bytes.u8(tiff + 1) == 0x49
    val be = bytes.u8(tiff) == 0x4d && bytes.u8(tiff + 1) == 0x4d
    if (!le && !be) return 1
    fun u16(at: Int) = if (le) bytes.u16le(at) else bytes.u16be(at)
    fun u32(at: Int) = if (le) bytes.u32le(at) else bytes.u32be(at)
    val ifd = tiff.toLong() + (u32(tiff + 4).toLong() and 0xffffffffL)
    if (ifd < 0 || ifd + 2 > bytes.size) return 1
    val start = ifd.toInt()
    val count = u16(start)
    for (i in 0 until count) {
        val entry = start + 2 + i * 12
        if (entry + 12 > bytes.size) return 1
        if (u16(entry) == 0x0112) {
            val value = u16(entry + 8)
            return if (value in 1..8) value else 1
        }
    }
    return 1
}

private fun hasExifHeader(bytes: ByteArray, offset: Int) =
    offset + 6 <= bytes.size && startsWithAscii(bytes, offset, "Exif") && bytes.u8(offset + 4) == 0 && bytes.u8(offset + 5) == 0

private fun safeImage(block: () -> RgbaImage?): RgbaImage? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

private fun safeBytes(block: () -> ByteArray?): ByteArray? = try {
    block()?.takeIf { it.isNotEmpty() && it.size <= MAX_READ_IMAGE_BYTES }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

private fun baseMimeType(mimeType: String) = mimeType.substringBefore(';').trim().lowercase()
private fun encodeBase64(bytes: ByteArray) = Base64.encode(bytes)
internal fun decodeBase64(data: String): ByteArray? = if (data.length > base64Size(MAX_READ_IMAGE_BYTES)) null else try {
    Base64.decode(data)
} catch (_: Exception) {
    try {
        Base64.Mime.decode(data)
    } catch (_: Exception) {
        null
    }
}

private fun base64Size(byteLength: Int) = ((byteLength + 2) / 3) * 4
private fun jsRound(value: Double) = kotlin.math.floor(value + 0.5).toInt()
private fun fixed2(value: Double): String {
    val scaled = kotlin.math.floor(kotlin.math.abs(value) * 100.0 + 0.5).toLong()
    val sign = if (value < 0) "-" else ""
    return sign + (scaled / 100) + "." + (scaled % 100).toString().padStart(2, '0')
}
