@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.cli

import kotlin.js.Promise
import kotlin.js.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.await
import kotlinx.coroutines.promise
import kotlinx.serialization.json.JsonObject

@JsExport
fun jsMissingFileMessage(absolutePath: String): String = missingFileMessage(absolutePath)

@JsExport
fun jsUnreadableFileMessage(absolutePath: String, reason: String): String =
    unreadableFileMessage(absolutePath, reason)

@JsExport
fun jsFileArgumentMimeType(bytes: dynamic): dynamic = fileArgumentMimeType(jsBytes(bytes)) ?: undefined

@JsExport
fun jsProcessLoadedFileArguments(input: dynamic): Promise<dynamic> =
    CoroutineScope(Dispatchers.Unconfined).promise(start = CoroutineStart.UNDISPATCHED) {
        val files = input?.files ?: emptyArray<dynamic>()
        val autoResize = input?.autoResizeImages != false
        val processImage = input?.processImage
        val pieces = mutableListOf<FileArgumentPiece>()
        val count = (files.length as Number).toInt()
        for (index in 0 until count) {
            val item = files[index]
            val path = item.absolutePath as String
            val bytes = jsBytes(item.bytes)
            val loaded = LoadedFileArgument(path, bytes)
            val mimeType = if (bytes.isEmpty()) null else fileArgumentMimeType(bytes)
            val processed = when {
                mimeType == null -> null
                processImage != null -> readProcessedImage(
                    awaitJs(processImage(item.bytes, mimeType, json("autoResizeImages" to autoResize))),
                )
                else -> null
            }
            processLoadedFileArgument(loaded, autoResize, processed)?.let(pieces::add)
        }
        val result = assembleFileArgumentPieces(pieces)
        json("text" to result.text, "images" to result.images.map(::imageToJs).toTypedArray())
    }

private suspend fun awaitJs(value: dynamic): dynamic =
    if (value == null || jsTypeOf(value.then) != "function") value
    else value.unsafeCast<Promise<dynamic>>().await()

private fun jsBytes(buffer: dynamic): ByteArray {
    val size = buffer?.byteLength ?: buffer?.length
    check(size is Number) { "Expected a byte buffer" }
    return ByteArray(size.toInt()) { index -> ((buffer[index] as Number).toInt() and 0xff).toByte() }
}

private fun readProcessedImage(result: dynamic): ProcessedFileImage {
    val hints = mutableListOf<String>()
    val rawHints = result?.hints
    if (rawHints != null) {
        val size = (rawHints.length as Number).toInt()
        for (index in 0 until size) hints += rawHints[index] as String
    }
    return ProcessedFileImage(
        ok = result?.ok == true,
        data = result?.data as? String ?: "",
        mimeType = result?.mimeType as? String ?: "",
        hints = hints,
        message = result?.message as? String ?: "",
    )
}

private fun imageToJs(image: JsonObject): dynamic = JSON.parse<dynamic>(image.toString())
