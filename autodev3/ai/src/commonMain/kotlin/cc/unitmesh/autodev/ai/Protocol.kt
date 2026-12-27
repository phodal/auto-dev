package cc.unitmesh.autodev.ai

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import kotlin.time.Clock

fun nowMs(): Long = Clock.System.now().toEpochMilliseconds()
fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
fun JsonObject.objects(key: String): List<JsonObject> = (get(key) as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
fun textBlock(text: String) = buildJsonObject { put("type", "text"); put("text", text) }

fun contentText(content: JsonElement, separator: String = "\n"): String =
    (content as? JsonPrimitive)?.contentOrNull ?: (content as? JsonArray).orEmpty()
        .filterIsInstance<JsonObject>().filter { it.string("type") == "text" }
        .joinToString(separator) { it.string("text").orEmpty() }

/** Retain provider-specific fields when a model or a message crosses a host boundary. */
data class Model(val fields: JsonObject) {
    val id: String get() = fields.string("id") ?: "unknown"
    val provider: String get() = fields.string("provider") ?: "unknown"
    val api: String get() = fields.string("api") ?: "unknown"

    override fun toString() = "Model(provider=$provider, id=$id, api=$api)"

    constructor(id: String, provider: String, api: String) : this(buildJsonObject {
        put("id", id)
        put("provider", provider)
        put("api", api)
    })
}

data class ToolDeclaration(
    val name: String,
    val description: String,
    val parameters: JsonObject,
    val constrainedSampling: JsonElement? = null
) {
    fun toJson() = buildJsonObject {
        put("name", name)
        put("description", description)
        put("parameters", parameters)
        constrainedSampling?.let { put("constrainedSampling", it) }
    }
}

data class ToolCall(val fields: JsonObject) {
    val id = requireNotNull(fields.string("id")) { "Missing tool call id" }
    val name = requireNotNull(fields.string("name")) { "Missing tool name" }
    val arguments: JsonObject get() = fields["arguments"] as? JsonObject ?: error("Expected object arguments for $name")

    constructor(id: String, name: String, arguments: JsonObject) : this(buildJsonObject {
        put("type", "toolCall")
        put("id", id)
        put("name", name)
        put("arguments", arguments)
    })
}

enum class StopReason(val wire: String) {
    STOP("stop"), TOOL_USE("toolUse"), LENGTH("length"), ABORTED("aborted"), ERROR("error")
}

/** Open roles allow host-only messages. Only the model projection may drop them. */
data class Message(val fields: JsonObject) {
    val role = requireNotNull(fields.string("role")) { "Missing message role" }
    val content: JsonElement get() = fields["content"] ?: JsonArray(emptyList())
    val text: String get() = contentText(content)
    val calls: List<ToolCall> get() = fields.objects("content")
        .filter { it.string("type") == "toolCall" }.map(::ToolCall)
    val stopReason: StopReason? get() = StopReason.entries.find { it.wire == fields.string("stopReason") }
    val isModelMessage: Boolean get() = role == "user" || role == "assistant" || role == "toolResult" || role == "system"

    companion object {
        fun user(text: String, images: List<JsonObject> = emptyList()) = Message(buildJsonObject {
            put("role", "user")
            put("content", JsonArray(listOf(textBlock(text)) + images))
            put("timestamp", nowMs())
        })

        fun assistant(
            model: Model,
            content: List<JsonObject>,
            stopReason: StopReason = StopReason.STOP,
            usage: JsonObject = emptyUsage(),
            error: String? = null
        ) = Message(buildJsonObject {
            put("role", "assistant")
            put("content", JsonArray(content))
            put("api", model.api)
            put("provider", model.provider)
            put("model", model.id)
            put("usage", usage)
            put("stopReason", stopReason.wire)
            error?.let { put("errorMessage", it) }
            put("timestamp", nowMs())
        })
    }
}

fun emptyUsage() = buildJsonObject {
    val counters = listOf("input", "output", "cacheRead", "cacheWrite")
    counters.forEach { put(it, 0) }
    put("totalTokens", 0)
    putJsonObject("cost") {
        counters.forEach { put(it, 0) }
        put("total", 0)
    }
}

/** Cooperative cancellation lets a tool batch settle its outstanding call ids. */
class AbortSignal(private val externallyAborted: () -> Boolean = { false }) {
    private val cancelled = MutableStateFlow(false)
    val aborted: Boolean get() = cancelled.value || externallyAborted()
    fun abort() { cancelled.value = true }
    suspend fun awaitAbort() {
        if (!aborted) cancelled.first { it }
    }
}

data class ModelRequest(
    val model: Model,
    val messages: List<Message>,
    val signal: AbortSignal,
    val thinkingLevel: String = "off",
    val sessionId: String? = null,
    val options: JsonObject = JsonObject(emptyMap())
) {
    override fun toString() = "ModelRequest(model=$model, messages=${messages.size}, thinkingLevel=$thinkingLevel)"
}

/** Start/update events contain a partial assistant message. The return value is the final message. */
data class AssistantFrame(val type: String, val partial: Message, val fields: JsonObject = JsonObject(emptyMap()))

fun interface ModelStream {
    suspend fun stream(request: ModelRequest, emit: suspend (AssistantFrame) -> Unit): Message
}
