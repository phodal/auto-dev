package cc.unitmesh.autodev.coding

import kotlin.js.json

/** Fresh event per handler so a mutation cannot leak into the next transform. */
internal fun inputEvent(text: dynamic, images: dynamic, source: String, delivery: dynamic): dynamic =
    json(
        "type" to "input",
        "text" to text,
        "images" to images,
        "source" to source,
        "streamingBehavior" to delivery,
    ).asDynamic()

/** Keep the previous images when a transform omits them. */
internal fun nextInputImages(current: dynamic, result: dynamic): dynamic {
    val provided = result?.images
    return if (provided == null) current else provided
}

/** Pi reports transform only when text or the images reference actually changed. */
internal fun inputResult(text: dynamic, images: dynamic, currentText: dynamic, currentImages: dynamic): dynamic =
    if (currentText != text || currentImages !== images)
        json("action" to "transform", "text" to currentText, "images" to currentImages)
    else json("action" to "continue")
