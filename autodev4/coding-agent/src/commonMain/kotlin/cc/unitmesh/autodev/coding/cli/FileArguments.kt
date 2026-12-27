package cc.unitmesh.autodev.coding.cli

import cc.unitmesh.autodev.coding.tools.detectSupportedImageMimeType
import cc.unitmesh.autodev.coding.tools.imageBlock
import cc.unitmesh.autodev.coding.tools.processReadImage
import cc.unitmesh.autodev.coding.tools.sniffBytes
import cc.unitmesh.autodev.coding.tools.splitBom
import kotlinx.serialization.json.JsonObject

data class LoadedFileArgument(
    val absolutePath: String,
    val bytes: ByteArray,
)

data class ProcessedFileImage(
    val ok: Boolean,
    val data: String = "",
    val mimeType: String = "",
    val hints: List<String> = emptyList(),
    val message: String = "",
)

data class ProcessedFileArguments(
    val text: String,
    val images: List<JsonObject>,
)

data class FileArgumentPiece(
    val text: String,
    val image: JsonObject? = null,
)

fun missingFileMessage(absolutePath: String): String = "File not found: $absolutePath"

fun unreadableFileMessage(absolutePath: String, reason: String): String =
    "Could not read file $absolutePath: $reason"

fun fileArgumentMimeType(bytes: ByteArray): String? =
    detectSupportedImageMimeType(sniffBytes(bytes))

fun defaultProcessFileImage(
    bytes: ByteArray,
    mimeType: String,
    autoResizeImages: Boolean = true,
): ProcessedFileImage {
    val processed = processReadImage(bytes, mimeType, autoResizeImages)
    return ProcessedFileImage(
        processed.ok, processed.data, processed.mimeType, processed.hints, processed.message,
    )
}

/** Assemble one host-loaded @file. Empty content is skipped. */
fun processLoadedFileArgument(
    file: LoadedFileArgument,
    autoResizeImages: Boolean = true,
    processedImage: ProcessedFileImage? = null,
): FileArgumentPiece? {
    if (file.bytes.isEmpty()) return null
    val mimeType = fileArgumentMimeType(file.bytes)
    if (mimeType != null) {
        val processed = processedImage ?: defaultProcessFileImage(file.bytes, mimeType, autoResizeImages)
        return imagePiece(file.absolutePath, processed)
    }
    val text = splitBom(file.bytes.decodeToString()).text
    return FileArgumentPiece("<file name=\"${file.absolutePath}\">\n$text\n</file>\n")
}

fun assembleFileArgumentPieces(pieces: List<FileArgumentPiece>): ProcessedFileArguments {
    val text = StringBuilder()
    val images = mutableListOf<JsonObject>()
    for (piece in pieces) {
        text.append(piece.text)
        if (piece.image != null) images += piece.image
    }
    return ProcessedFileArguments(text.toString(), images)
}

fun processLoadedFileArguments(
    files: List<LoadedFileArgument>,
    autoResizeImages: Boolean = true,
    processImage: ((ByteArray, String, Boolean) -> ProcessedFileImage)? = null,
): ProcessedFileArguments {
    val pieces = files.mapNotNull { file ->
        val mimeType = if (file.bytes.isEmpty()) null else fileArgumentMimeType(file.bytes)
        val processed = if (mimeType != null && processImage != null) {
            processImage(file.bytes, mimeType, autoResizeImages)
        } else {
            null
        }
        processLoadedFileArgument(file, autoResizeImages, processed)
    }
    return assembleFileArgumentPieces(pieces)
}

private fun imagePiece(absolutePath: String, processed: ProcessedFileImage): FileArgumentPiece {
    if (!processed.ok) {
        return FileArgumentPiece("<file name=\"$absolutePath\">${processed.message}</file>\n")
    }
    val body = if (processed.hints.isEmpty()) "" else processed.hints.joinToString("\n")
    return FileArgumentPiece(
        "<file name=\"$absolutePath\">$body</file>\n",
        imageBlock(processed.data, processed.mimeType),
    )
}
