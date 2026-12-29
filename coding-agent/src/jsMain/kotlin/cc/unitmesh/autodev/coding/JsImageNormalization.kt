@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.startPromise
import cc.unitmesh.autodev.coding.tools.*
import kotlin.js.Promise
import kotlin.js.json

@JsExport
fun jsDetectSupportedImageMimeType(bytes: dynamic): String? =
    detectSupportedImageMimeType(sniffBytes(jsImageBytes(bytes)))

/** No global codec. Each host owns its optional Photon module. */
@JsExport
class JsImageProcessor(photon: dynamic = undefined) {
    private val codec = if (photon == null) null else PhotonCodec(photon)

    fun process(bytes: dynamic, mimeType: String, options: dynamic = undefined): Promise<dynamic> = startPromise {
        processImage(jsImageBytes(bytes), mimeType, readProcessOptions(options), codec).export()
    }

    fun resize(bytes: dynamic, mimeType: String, options: dynamic = undefined): Promise<dynamic> = startPromise {
        resizeImage(jsImageBytes(bytes), mimeType, readResizeOptions(options), codec)?.export()
    }

    fun normalize(content: dynamic, options: dynamic = undefined): Promise<dynamic> = startPromise {
        val result = normalizeToolResultImages(readBlocks(content), readProcessOptions(options), codec)
        if (!result.changed) content else result.content.mapIndexed { index, block ->
            val source = result.sourceIndex[index]
            if (source >= 0) content[source] else exportBlock(block)
        }.toTypedArray()
    }

    fun png(data: String, mimeType: String): dynamic {
        val bytes = decodeBase64(data) ?: return null
        val converted = convertToPng(bytes, mimeType, codec) ?: return null
        return json("data" to converted.first, "mimeType" to converted.second)
    }
}

@JsExport
fun jsFormatDimensionNote(result: dynamic): dynamic {
    val note = formatDimensionNote(
        ResizedImage(
            data = result?.data as? String ?: "",
            mimeType = result?.mimeType as? String ?: "",
            originalWidth = (result?.originalWidth as? Number)?.toInt() ?: 0,
            originalHeight = (result?.originalHeight as? Number)?.toInt() ?: 0,
            width = (result?.width as? Number)?.toInt() ?: 0,
            height = (result?.height as? Number)?.toInt() ?: 0,
            wasResized = result?.wasResized == true,
        ),
    )
    return note ?: undefined
}

private fun readProcessOptions(options: dynamic): ProcessImageOptions = ProcessImageOptions(
    autoResizeImages = options?.autoResizeImages != false,
    resizeOptions = readResizeOptions(options?.resizeOptions ?: options),
)

private fun readResizeOptions(options: dynamic): ImageResizeOptions {
    if (options == null) return ImageResizeOptions()
    return ImageResizeOptions(
        maxWidth = intOr(options.maxWidth, 2000),
        maxHeight = intOr(options.maxHeight, 2000),
        maxBytes = intOr(options.maxBytes, 4_718_592),
        jpegQuality = intOr(options.jpegQuality, 80),
    )
}

private fun intOr(value: dynamic, fallback: Int) = (value as? Number)?.toInt() ?: fallback

private class PhotonCodec(private val photon: dynamic) : ImagePixelCodec {
    init {
        require(photon.PhotonImage != null && jsTypeOf(photon.resize) == "function") { "Photon image codec is required" }
    }

    /** Photon owns WASM objects and each allocation must be freed on failure too. */
    private inline fun <T> useImage(create: () -> dynamic, use: (dynamic) -> T): T? = try {
        val image = create()
        try { use(image) } finally { image.free() }
    } catch (_: dynamic) {
        null
    }

    private fun read(image: dynamic): RgbaImage? {
        val width = (image.get_width() as Number).toInt()
        val height = (image.get_height() as Number).toInt()
        if (!withinPixelBudget(width, height)) return null
        return RgbaImage(width, height, bytesView(image.get_raw_pixels(), width * height * 4))
    }

    private fun allocate(image: RgbaImage): dynamic {
        val ctor = photon.PhotonImage
        val pixels = unsignedView(image.pixels)
        val width = image.width
        val height = image.height
        return js("new ctor(pixels, width, height)")
    }

    override fun decode(bytes: ByteArray): RgbaImage? =
        useImage({ photon.PhotonImage.new_from_byteslice(unsignedView(bytes)) }, ::read)

    override fun resize(image: RgbaImage, width: Int, height: Int): RgbaImage? =
        useImage({ allocate(image) }) { source ->
            useImage({ photon.resize(source, width, height, photon.SamplingFilter.Lanczos3) }, ::read)
        }

    override fun encodePng(image: RgbaImage): ByteArray? =
        useImage({ allocate(image) }) { jsImageBytes(it.get_bytes()) }

    override fun encodeJpeg(image: RgbaImage, quality: Int): ByteArray? =
        useImage({ allocate(image) }) { jsImageBytes(it.get_bytes_jpeg(quality)) }
}

private fun readBlocks(content: dynamic): List<ToolResultImageBlock> {
    if (content == null) return emptyList()
    val size = (content.length as Number).toInt()
    return List(size) { index ->
        val block = content[index]
        ToolResultImageBlock(
            type = block?.type as? String ?: "",
            text = block?.text as? String ?: "",
            data = block?.data as? String ?: "",
            mimeType = block?.mimeType as? String ?: "",
        )
    }
}

private fun exportBlock(block: ToolResultImageBlock): dynamic =
    if (block.type == "image") json("type" to "image", "data" to block.data, "mimeType" to block.mimeType)
    else json("type" to "text", "text" to block.text)

private fun ProcessImageResult.export(): dynamic = if (ok) {
    json("ok" to true, "data" to data, "mimeType" to mimeType, "hints" to hints.toTypedArray())
} else {
    json("ok" to false, "message" to message)
}

private fun ResizedImage.export(): dynamic = json(
    "data" to data, "mimeType" to mimeType, "originalWidth" to originalWidth, "originalHeight" to originalHeight,
    "width" to width, "height" to height, "wasResized" to wasResized,
)

private fun jsImageBytes(bytes: dynamic) = bytesView(bytes, MAX_READ_IMAGE_BYTES)

// Kotlin/JS ByteArray is an Int8Array. Reinterpret the same bytes, including a Buffer's offset.
private fun bytesView(bytes: dynamic, max: Int): ByteArray {
    if (js("ArrayBuffer.isView(bytes)") != true || bytes.BYTES_PER_ELEMENT != 1 ||
        (bytes.byteLength as Double) > max.toDouble()) return ByteArray(0)
    return js("new Int8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength)").unsafeCast<ByteArray>()
}

private fun unsignedView(bytes: ByteArray): dynamic =
    js("new Uint8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength)")
