package cc.unitmesh.autodev.coding.cli

import kotlinx.serialization.json.JsonObject

data class InitialMessageResult(
    val initialMessage: String?,
    val initialImages: List<JsonObject>?,
    val remainingMessages: List<String>,
)

/** Compose a prompt from input already collected by the host. */
fun buildInitialMessage(
    messages: List<String>,
    fileText: String? = null,
    fileImages: List<JsonObject>? = null,
    stdinContent: String? = null,
): InitialMessageResult {
    val parts = listOfNotNull(stdinContent, fileText?.takeIf { it.isNotEmpty() }, messages.firstOrNull())
    return InitialMessageResult(
        initialMessage = parts.takeIf { it.isNotEmpty() }?.joinToString(""),
        initialImages = fileImages?.takeIf { it.isNotEmpty() },
        remainingMessages = messages.drop(1),
    )
}
