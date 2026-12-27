package cc.unitmesh.autodev.ai.faux

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.streamjson.ToolCallArgumentsStream
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.random.Random

internal class FauxDeltas(min: Int, max: Int, private val rate: Double) {
    private val minimum = minOf(min, max).coerceAtLeast(1)
    private val maximum = max.coerceAtLeast(minimum)

    suspend fun stream(reply: Message, signal: AbortSignal, emit: suspend (AssistantFrame) -> Unit): Message {
        val blocks = mutableListOf<JsonObject>()
        fun snapshot(reason: String) = Message(JsonObject(reply.fields + mapOf(
            "content" to JsonArray(blocks.toList()), "stopReason" to JsonPrimitive(reason)
        )))
        fun aborted() = Message(JsonObject(snapshot("aborted").fields + mapOf(
            "errorMessage" to JsonPrimitive("Request was aborted"), "timestamp" to JsonPrimitive(nowMs())
        )))
        if (signal.aborted) return aborted()
        emit(AssistantFrame("start", snapshot("pending")))
        for ((index, block) in reply.fields.objects("content").withIndex()) {
            if (signal.aborted) return aborted()
            val type = block.string("type") ?: error("Missing content type")
            val tool = type == "toolCall"
            val prefix = if (tool) "toolcall" else type
            val arguments = if (tool) ToolCallArgumentsStream() else null
            val text = if (tool) block.getValue("arguments").toString() else block.string(type).orEmpty()
            fun partial(value: JsonElement) = buildJsonObject {
                put("type", type)
                if (tool) {
                    put("id", block.getValue("id"))
                    put("name", block.getValue("name"))
                    put("arguments", value)
                } else put(type, value)
            }
            suspend fun frame(phase: String, key: String? = null, value: JsonElement? = null) {
                val fields = buildJsonObject {
                    put("contentIndex", index)
                    if (key != null && value != null) put(key, value)
                }
                emit(AssistantFrame("${prefix}_$phase", snapshot("pending"), fields))
            }

            blocks.add(partial(if (tool) JsonObject(emptyMap()) else JsonPrimitive("")))
            frame("start")
            var offset = 0
            // Even an empty string produces a single delta.
            do {
                val size = Random.nextLong(minimum.toLong(), maximum.toLong() + 1) * 4
                val end = minOf(offset + size, text.length.toLong()).toInt()
                val chunk = text.substring(offset, end)
                if (rate > 0) {
                    val ms = (tokens(chunk.length) * 1000.0 / rate).toLong().coerceAtLeast(1)
                    withTimeoutOrNull(ms) { signal.awaitAbort() }
                } else yield()
                if (signal.aborted) return aborted()
                blocks[index] = partial(arguments?.append(chunk) ?: JsonPrimitive(text.substring(0, end)))
                frame("delta", "delta", JsonPrimitive(chunk))
                offset = end
            } while (offset < text.length)
            if (tool) {
                blocks[index] = partial(block.getValue("arguments"))
                frame("end", "toolCall", block)
            } else frame("end", "content", JsonPrimitive(text))
        }
        return reply
    }
}
