package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import kotlinx.serialization.json.*

internal class ChatCache(request: ModelRequest, compat: JsonObject) {
    private val retention = request.options.string("cacheRetention")
        ?: if ((request.options["env"] as? JsonObject)?.string("PI_CACHE_RETENTION") == "long") "long" else "short"
    private val session = request.sessionId?.takeIf { retention != "none" && it.isNotEmpty() }
    val affinity = session?.takeIf { compat.chatFlag("sendSessionAffinityHeaders") }
    val long = retention == "long" && compat.chatFlag("supportsLongCacheRetention")
    val key = when (compat.string("promptCacheKeyMode")) {
        "enabled" -> session
        null, "auto" -> session?.takeIf { long || request.model.chatHost() == "api.openai.com" }
        else -> null
    }?.responsesText(64)

    private val marker = if (retention != "none" && compat.string("cacheControlFormat") == "anthropic") {
        buildJsonObject {
            put("type", "ephemeral")
            if (long) put("ttl", "1h")
        }
    } else null

    fun tools(tools: List<JsonObject>): JsonArray {
        if (marker == null || tools.isEmpty()) return JsonArray(tools)
        return JsonArray(tools.dropLast(1) + JsonObject(tools.last() + ("cache_control" to marker)))
    }

    fun messages(messages: List<JsonObject>): JsonArray {
        if (marker == null) return JsonArray(messages)
        val result = messages.toMutableList()
        fun mark(index: Int): Boolean {
            val message = result[index]
            val parts = when (val content = message["content"]) {
                is JsonPrimitive -> listOf(textBlock(content.contentOrNull?.takeIf { it.isNotEmpty() } ?: return false))
                is JsonArray -> message.objects("content")
                else -> return false
            }.toMutableList()
            val last = parts.indexOfLast { it.string("type") == "text" }
            if (last < 0) return false
            parts[last] = JsonObject(parts[last] + ("cache_control" to marker))
            result[index] = JsonObject(message + ("content" to JsonArray(parts)))
            return true
        }
        val first = result.indexOfFirst { it.string("role") in listOf("system", "developer") }
        if (first >= 0) mark(first)
        for (i in result.indices.reversed()) {
            if (result[i].string("role") in listOf("user", "assistant", "tool") && mark(i)) break
        }
        return JsonArray(result)
    }
}
