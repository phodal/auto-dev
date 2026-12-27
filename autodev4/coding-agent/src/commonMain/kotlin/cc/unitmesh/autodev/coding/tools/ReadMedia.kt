package cc.unitmesh.autodev.coding.tools

import kotlin.io.encoding.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val IMAGE_SNIFF_BYTES = 4100
internal const val MAX_READ_IMAGE_BYTES = 16 * 1024 * 1024
private const val INLINE_MAX_EDGE = 2000
private const val INLINE_MAX_BASE64 = 4718592
private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)

internal data class ProcessedReadImage(
    val ok: Boolean,
    val data: String = "",
    val mimeType: String = "",
    val hints: List<String> = emptyList(),
    val message: String = ""
)

internal fun sniffBytes(bytes: ByteArray) =
    if (bytes.size <= IMAGE_SNIFF_BYTES) bytes else bytes.copyOf(IMAGE_SNIFF_BYTES)

/** A file port may reject a large attachment after inspecting only the leading bytes. */
fun exceedsReadImageLimit(length: Long, prefix: (Int) -> ByteArray): Boolean =
    length > MAX_READ_IMAGE_BYTES && detectSupportedImageMimeType(prefix(IMAGE_SNIFF_BYTES)) != null

internal fun detectSupportedImageMimeType(buffer: ByteArray): String? {
    if (startsWith(buffer, byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()))) {
        return if (buffer.size > 3 && buffer.u8(3) == 0xf7) null else "image/jpeg"
    }
    if (startsWith(buffer, PNG_SIGNATURE)) {
        return if (isPng(buffer) && !isAnimatedPng(buffer)) "image/png" else null
    }
    if (startsWithAscii(buffer, 0, "GIF87a") || startsWithAscii(buffer, 0, "GIF89a")) return "image/gif"
    if (startsWithAscii(buffer, 0, "RIFF") && startsWithAscii(buffer, 8, "WEBP")) return "image/webp"
    if (startsWithAscii(buffer, 0, "BM") && isBmp(buffer)) return "image/bmp"
    return null
}

internal fun processReadImage(bytes: ByteArray, mimeType: String, autoResize: Boolean = true): ProcessedReadImage {
    if (bytes.size > MAX_READ_IMAGE_BYTES) return omitResize()
    val base = mimeType.substringBefore(';').trim().lowercase()
    if (base == "image/bmp") {
        val (width, height) = bmpSize(bytes) ?: return omitConvert()
        // Conversion allocates RGBA rows. Bound both dimensions before computing the stride.
        if (width !in 1..INLINE_MAX_EDGE || height !in 1..INLINE_MAX_EDGE) return omitResize()
        if (autoResize && (width * 4 + 1) * height >= INLINE_MAX_BASE64 / 4 * 3) return omitResize()
    }
    val converted = if (base == "image/bmp") bmpToPng(bytes) else null
    val payload = converted ?: bytes
    val outMime = when {
        converted != null -> "image/png"
        base == "image/jpg" -> "image/jpeg"
        base in setOf("image/png", "image/jpeg", "image/gif", "image/webp") -> base
        else -> return omitConvert()
    }
    val hints = mutableListOf<String>()
    if (converted != null) hints += "[Image converted from image/bmp to image/png.]"
    if (autoResize) {
        val size = imageSize(payload, outMime) ?: return omitResize()
        val encoded = ((payload.size + 2) / 3) * 4
        if (size.first !in 1..INLINE_MAX_EDGE || size.second !in 1..INLINE_MAX_EDGE || encoded >= INLINE_MAX_BASE64) {
            return omitResize()
        }
    }
    return ProcessedReadImage(true, Base64.encode(payload), outMime, hints)
}

internal fun readImageNote(shown: String, detectedMime: String, processed: ProcessedReadImage): String {
    if (!processed.ok) return "Read image file $shown [$detectedMime]\n${processed.message}"
    return buildString {
        append("Read image file $shown [${processed.mimeType}]")
        processed.hints.forEach { append('\n').append(it) }
    }
}

internal fun imageBlock(data: String, mimeType: String): JsonObject = buildJsonObject {
    put("type", "image")
    put("data", data)
    put("mimeType", mimeType)
}

internal fun imageStructured(data: String, mimeType: String, note: String) = buildJsonObject {
    put("type", "image")
    put("data", data)
    put("mimeType", mimeType)
    put("note", note)
}

private fun omitConvert() = ProcessedReadImage(
    false, message = "[Image omitted: could not be converted to a supported inline image format.]"
)

private fun omitResize() = ProcessedReadImage(
    false, message = "[Image omitted: could not be resized below the inline image size limit.]"
)

private fun ByteArray.u8(i: Int) = this[i].toInt() and 0xff
private fun ByteArray.u16le(i: Int) = u8(i) or (u8(i + 1) shl 8)
private fun ByteArray.u16be(i: Int) = (u8(i) shl 8) or u8(i + 1)
private fun ByteArray.u32le(i: Int) =
    u8(i) + (u8(i + 1) shl 8) + (u8(i + 2) shl 16) + (u8(i + 3) shl 24)
private fun ByteArray.u32be(i: Int) =
    (u8(i) shl 24) + (u8(i + 1) shl 16) + (u8(i + 2) shl 8) + u8(i + 3)
private fun ByteArray.i32le(i: Int) = u32le(i)

private fun startsWith(buffer: ByteArray, bytes: ByteArray): Boolean {
    if (buffer.size < bytes.size) return false
    return bytes.indices.all { buffer[it] == bytes[it] }
}

private fun startsWithAscii(buffer: ByteArray, offset: Int, text: String): Boolean {
    if (buffer.size < offset + text.length) return false
    return text.indices.all { buffer.u8(offset + it) == text[it].code }
}

private fun isPng(buffer: ByteArray) =
    buffer.size >= 16 && buffer.u32be(PNG_SIGNATURE.size) == 13 && startsWithAscii(buffer, 12, "IHDR")

private fun isAnimatedPng(buffer: ByteArray): Boolean {
    var offset = PNG_SIGNATURE.size
    while (offset + 8 <= buffer.size) {
        val chunkLength = buffer.u32be(offset)
        if (startsWithAscii(buffer, offset + 4, "acTL")) return true
        if (startsWithAscii(buffer, offset + 4, "IDAT")) return false
        if (chunkLength !in 0..buffer.size - offset - 12) return false
        offset += 12 + chunkLength
    }
    return false
}

private fun isBmp(buffer: ByteArray): Boolean {
    if (buffer.size < 26) return false
    val declared = buffer.u32le(2)
    val pixelOffset = buffer.u32le(10)
    val dib = buffer.u32le(14)
    if (declared != 0 && declared < 26) return false
    if (pixelOffset < 14 + dib) return false
    if (declared != 0 && pixelOffset >= declared) return false
    val planes: Int
    val bits: Int
    if (dib == 12) {
        planes = buffer.u16le(22)
        bits = buffer.u16le(24)
    } else if (dib in 40..124) {
        if (buffer.size < 30) return false
        planes = buffer.u16le(26)
        bits = buffer.u16le(28)
    } else return false
    return planes == 1 && bits in setOf(1, 4, 8, 16, 24, 32)
}

private fun imageSize(bytes: ByteArray, mimeType: String): Pair<Int, Int>? = when (mimeType) {
    "image/png" -> if (bytes.size >= 24) bytes.u32be(16) to bytes.u32be(20) else null
    "image/gif" -> if (bytes.size >= 10) bytes.u16le(6) to bytes.u16le(8) else null
    "image/jpeg" -> jpegSize(bytes)
    "image/webp" -> webpSize(bytes)
    "image/bmp" -> bmpSize(bytes)
    else -> null
}

private fun jpegSize(bytes: ByteArray): Pair<Int, Int>? {
    var i = 2
    while (i + 8 < bytes.size) {
        if (bytes.u8(i) != 0xff) {
            i++
            continue
        }
        val marker = bytes.u8(i + 1)
        if (marker == 0xd8 || marker == 0xd9 || marker == 0x01 || marker in 0xd0..0xd7) {
            i += 2
            continue
        }
        if (i + 3 >= bytes.size) return null
        val length = bytes.u16be(i + 2)
        if (marker in 0xc0..0xc2 && i + 8 < bytes.size) return bytes.u16be(i + 7) to bytes.u16be(i + 5)
        if (length < 2) return null
        i += 2 + length
    }
    return null
}

private fun webpSize(bytes: ByteArray): Pair<Int, Int>? {
    if (bytes.size < 30) return null
    return when {
        startsWithAscii(bytes, 12, "VP8X") && bytes.size >= 30 ->
            (1 + (bytes.u8(24) or (bytes.u8(25) shl 8) or (bytes.u8(26) shl 16))) to
                (1 + (bytes.u8(27) or (bytes.u8(28) shl 8) or (bytes.u8(29) shl 16)))
        startsWithAscii(bytes, 12, "VP8L") && bytes.size >= 25 -> {
            val bits = bytes.u32le(21)
            (1 + (bits and 0x3fff)) to (1 + ((bits shr 14) and 0x3fff))
        }
        startsWithAscii(bytes, 12, "VP8 ") && bytes.size >= 30 ->
            (bytes.u16le(26) and 0x3fff) to (bytes.u16le(28) and 0x3fff)
        else -> null
    }
}

private fun bmpSize(bytes: ByteArray): Pair<Int, Int>? {
    if (bytes.size < 26) return null
    val dib = bytes.u32le(14)
    return if (dib == 12) bytes.u16le(18) to bytes.u16le(20)
    else bytes.i32le(18) to kotlin.math.abs(bytes.i32le(22))
}

private fun bmpToPng(bytes: ByteArray): ByteArray? {
    if (!isBmp(bytes) || bytes.size < 26) return null
    val dib = bytes.u32le(14)
    val pixelOffset = bytes.u32le(10)
    val width: Int
    val heightRaw: Int
    val bits: Int
    val compression: Int
    if (dib == 12) {
        width = bytes.u16le(18)
        heightRaw = bytes.u16le(20)
        bits = bytes.u16le(24)
        compression = 0
    } else {
        if (bytes.size < 54) return null
        width = bytes.i32le(18)
        heightRaw = bytes.i32le(22)
        bits = bytes.u16le(28)
        compression = bytes.u32le(30)
    }
    if (width <= 0 || heightRaw == 0 || compression != 0 || bits !in setOf(8, 24, 32)) return null
    val topDown = heightRaw < 0
    val height = kotlin.math.abs(heightRaw)
    val stride = ((width * bits + 31) / 32) * 4
    if (pixelOffset !in 0..bytes.size || stride * height > bytes.size - pixelOffset) return null
    val palette = if (bits == 8) {
        val colors = if (dib == 12) 0 else bytes.u32le(46).let { if (it == 0) 256 else it }
        val start = 14 + dib
        if (colors !in 1..256 || start + colors * 4 > pixelOffset) return null
        ByteArray(colors * 3) { i ->
            val entry = start + (i / 3) * 4
            bytes[entry + when (i % 3) { 0 -> 2; 1 -> 1; else -> 0 }]
        }
    } else null
    val rgba = ByteArray(width * height * 4)
    for (y in 0 until height) {
        val srcY = if (topDown) y else height - 1 - y
        val row = pixelOffset + srcY * stride
        for (x in 0 until width) {
            val dest = (y * width + x) * 4
            when (bits) {
                8 -> {
                    val index = bytes.u8(row + x)
                    val p = index * 3
                    if (palette == null || p + 2 >= palette.size) return null
                    rgba[dest] = palette[p]
                    rgba[dest + 1] = palette[p + 1]
                    rgba[dest + 2] = palette[p + 2]
                    rgba[dest + 3] = 0xff.toByte()
                }
                24 -> {
                    val p = row + x * 3
                    rgba[dest] = bytes[p + 2]
                    rgba[dest + 1] = bytes[p + 1]
                    rgba[dest + 2] = bytes[p]
                    rgba[dest + 3] = 0xff.toByte()
                }
                else -> {
                    val p = row + x * 4
                    rgba[dest] = bytes[p + 2]
                    rgba[dest + 1] = bytes[p + 1]
                    rgba[dest + 2] = bytes[p]
                    rgba[dest + 3] = bytes[p + 3]
                }
            }
        }
    }
    return encodePng(width, height, rgba)
}

private fun encodePng(width: Int, height: Int, rgba: ByteArray): ByteArray {
    val raw = ByteArray((width * 4 + 1) * height)
    for (y in 0 until height) {
        val dest = y * (width * 4 + 1)
        raw[dest] = 0
        rgba.copyInto(raw, dest + 1, y * width * 4, (y + 1) * width * 4)
    }
    val ihdr = ByteArray(13)
    writeInt(ihdr, 0, width)
    writeInt(ihdr, 4, height)
    ihdr[8] = 8
    ihdr[9] = 6
    val idat = zlibStored(raw)
    val chunks = listOf(PNG_SIGNATURE, chunk("IHDR", ihdr), chunk("IDAT", idat), chunk("IEND", ByteArray(0)))
    val out = ByteArray(chunks.sumOf { it.size })
    var offset = 0
    for (part in chunks) {
        part.copyInto(out, offset)
        offset += part.size
    }
    return out
}

private fun chunk(type: String, data: ByteArray): ByteArray {
    val out = ByteArray(12 + data.size)
    writeInt(out, 0, data.size)
    type.forEachIndexed { i, c -> out[4 + i] = c.code.toByte() }
    data.copyInto(out, 8)
    writeInt(out, 8 + data.size, crc32(out, 4, 8 + data.size))
    return out
}

private fun zlibStored(data: ByteArray): ByteArray {
    val blocks = if (data.isEmpty()) 1 else (data.size + 65534) / 65535
    val out = ByteArray(2 + blocks * 5 + data.size + 4)
    out[0] = 0x78
    out[1] = 0x01
    var src = 0
    var dest = 2
    while (src < data.size || (data.isEmpty() && dest == 2)) {
        val n = minOf(65535, data.size - src)
        val last = src + n >= data.size
        out[dest] = if (last) 1 else 0
        out[dest + 1] = (n and 0xff).toByte()
        out[dest + 2] = ((n shr 8) and 0xff).toByte()
        out[dest + 3] = (n.inv() and 0xff).toByte()
        out[dest + 4] = ((n.inv() shr 8) and 0xff).toByte()
        data.copyInto(out, dest + 5, src, src + n)
        dest += 5 + n
        src += n
        if (data.isEmpty()) break
    }
    writeInt(out, dest, adler32(data))
    return out
}

private fun writeInt(target: ByteArray, offset: Int, value: Int) {
    target[offset] = (value ushr 24).toByte()
    target[offset + 1] = (value ushr 16).toByte()
    target[offset + 2] = (value ushr 8).toByte()
    target[offset + 3] = value.toByte()
}

private val crcTable = IntArray(256) { n ->
    var c = n
    repeat(8) { c = if (c and 1 != 0) 0xedb88320.toInt() xor (c ushr 1) else c ushr 1 }
    c
}

private fun crc32(bytes: ByteArray, start: Int, end: Int): Int {
    var c = 0xffffffff.toInt()
    for (i in start until end) c = crcTable[(c xor bytes.u8(i)) and 0xff] xor (c ushr 8)
    return c xor 0xffffffff.toInt()
}

private fun adler32(data: ByteArray): Int {
    var a = 1
    var b = 0
    for (byte in data) {
        a = (a + byte.u8()) % 65521
        b = (b + a) % 65521
    }
    return (b shl 16) or a
}

private fun Byte.u8() = toInt() and 0xff
