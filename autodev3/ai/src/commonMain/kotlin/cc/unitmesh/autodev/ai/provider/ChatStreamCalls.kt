package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.streamjson.ToolCallArgumentsStream
import kotlinx.serialization.json.*

/** The first id is the replay id. Later ids on the same index are aliases for subsequent deltas. */
internal class ChatStreamCalls(request: ModelRequest) {
    private val byIndex = mutableMapOf<Int, ChatStreamCall>()
    private val byId = mutableMapOf<String, ChatStreamCall>()
    private val byPosition = mutableMapOf<Int, ChatStreamCall>()
    private val tools by lazy {
        val compat = request.model.fields["compat"] as? JsonObject
        if (compat?.get("supportsOpenAIGrammarTools") == JsonPrimitive(true)) Transcript.tools(request.messages)
        else emptyMap()
    }

    val hasCalls get() = byPosition.isNotEmpty()
    operator fun get(position: Int) = byPosition.getValue(position)

    fun resolve(delta: JsonObject, nextPosition: Int): Pair<ChatStreamCall, String> {
        val index = delta["index"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.int?.also { require(it >= 0) }
        val id = delta.chatText("id")?.takeIf { it.isNotEmpty() }
        val indexed = index?.let { byIndex[it] }
        val identified = id?.let { byId[it] }
        check(indexed == null || identified == null || indexed === identified)
        val existing = if (index == null && id == null && hasCalls) byPosition.values.single() else indexed ?: identified
        val call = existing ?: ChatStreamCall(nextPosition).also { byPosition[nextPosition] = it }
        if (index != null) {
            check(call.index == null || call.index == index)
            call.index = index
            byIndex[index] = call
        }
        if (id != null) {
            if (call.id.isEmpty()) call.id = id
            byId[id] = call
        }
        val function = delta["function"]?.takeUnless { it == JsonNull }?.jsonObject
        val custom = if (function == null) delta["custom"]?.takeUnless { it == JsonNull }?.jsonObject else null
        (function ?: custom)?.chatText("name")?.let { if (it != call.name) call.name += it }
        if (custom != null) {
            if (call.custom == null) call.useGrammar(tools[call.name]?.responsesGrammar()?.property ?: "input")
            return call to custom.chatText("input").orEmpty()
        }
        val piece = function?.chatText("arguments").orEmpty()
        check(piece.isEmpty() || call.custom == null)
        return call to piece
    }
}

internal class ChatStreamCall(val position: Int) {
    var index: Int? = null
    var id = ""
    var name = ""
    private val arguments = ToolCallArgumentsStream()
    var custom: GrammarInput? = null
        private set

    fun useGrammar(property: String) {
        check(arguments.text.isEmpty())
        custom = GrammarInput(property, "")
    }

    private var preview = JsonObject(emptyMap())
    val block get() = ToolCall(id, name, custom?.value ?: preview).fields

    fun append(piece: String): String {
        custom?.let { return it.append(piece).orEmpty() }
        preview = arguments.append(piece)
        return piece
    }

    fun finish(): JsonObject {
        if (custom != null) return block
        val parsed = arguments.finish()
        val fields = ToolCall(id, name, parsed.arguments).fields
        val error = parsed.argumentsError ?: return fields
        return JsonObject(fields + ("argumentsError" to JsonPrimitive(error)))
    }
}
