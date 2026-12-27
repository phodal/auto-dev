package cc.unitmesh.autodev.ai.provider

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.streamjson.ToolCallArgumentsStream
import kotlinx.serialization.json.*

/** Parser state is never attached to transcript blocks or emitted in events. */
internal class ResponsesSlot private constructor(
    private val item: JsonObject,
    val index: Int,
    val channel: String,
    customProperty: String? = null,
) {
    private val type = item.string("type")
    private val id = item.word("id")
    private val arguments = if (type == "function_call") ToolCallArgumentsStream() else null
    private val custom = customProperty?.let { GrammarInput(it, item.word("input").orEmpty()) }
    val isCall get() = channel == "toolcall"

    var block = when (channel) {
        "toolcall" -> buildJsonObject {
            val call = requireNotNull(item.word("call_id"))
            val name = requireNotNull(item.word("name"))
            require(call.isNotBlank() && '|' !in call && !id.isNullOrBlank() && '|' !in id && name.isNotBlank())
            put("type", "toolCall")
            put("id", "$call|$id")
            put("name", name)
            item.word("namespace")?.let { put("namespace", it) }
            put("arguments", custom?.value ?: requireNotNull(arguments).append(item.word("arguments").orEmpty()))
        }
        else -> buildJsonObject { put("type", channel); put(channel, "") }
    }
        private set

    private fun update(key: String, value: JsonElement) {
        block = JsonObject(block + (key to value))
    }

    /** The wire sends final JSON both in arguments.done and in output_item.done. */
    fun delta(event: String, wire: JsonObject): String? {
        wire.word("item_id")?.let { require(it == id) }
        val part = wire.word("delta")
        return when (event) {
            "response.function_call_arguments.delta" -> {
                val text = requireNotNull(part)
                update("arguments", requireNotNull(arguments).append(text))
                text
            }
            "response.function_call_arguments.done" -> {
                val complete = requireNotNull(arguments).replace(requireNotNull(wire.word("arguments")))
                update("arguments", complete.arguments)
                complete.delta?.takeUnless { it.isEmpty() }
            }
            "response.custom_tool_call_input.delta" -> {
                val result = requireNotNull(custom).append(requireNotNull(part))
                update("arguments", custom.value)
                result
            }
            "response.custom_tool_call_input.done" -> closeCustom(wire.word("input"))
            else -> {
                require(channel == if (event.startsWith("response.reasoning")) "thinking" else "text")
                val delta = if (event == "response.reasoning_summary_part.done") "\n\n" else requireNotNull(part)
                update(channel, JsonPrimitive(block.string(channel).orEmpty() + delta))
                delta
            }
        }
    }

    private fun closeCustom(input: String?): String? {
        val delta = requireNotNull(custom).close(input)
        update("arguments", custom.value)
        return delta
    }

    fun complete(final: JsonObject): String? {
        require(final.string("type") == type && final.string("id") == id)
        when (channel) {
            "thinking" -> {
                fun parts(key: String) = final.objects(key).joinToString("\n\n") { it.string("text").orEmpty() }
                val text = parts("summary").ifEmpty { parts("content") }.ifEmpty { block.string(channel).orEmpty() }
                update("thinking", JsonPrimitive(text))
                update("thinkingSignature", JsonPrimitive(final.toString()))
            }
            "text" -> {
                if ("content" in final) update("text", JsonPrimitive(final.objects("content").joinToString("") {
                    it.string("text") ?: it.string("refusal").orEmpty()
                }))
                val signature = buildJsonObject {
                    put("v", 1)
                    id?.let { put("id", it) }
                    (final.string("phase") ?: item.string("phase"))?.let { put("phase", it) }
                }
                if (id != null) update("textSignature", JsonPrimitive(signature.toString()))
            }
            "toolcall" -> {
                for (key in listOf("name", "call_id")) require(final.word(key) == item.word(key))
                final.word("status")?.let { require(it == "completed" || it == "incomplete") }
                final.word("namespace")?.let {
                    require(item.word("namespace") == null || item.word("namespace") == it)
                    update("namespace", JsonPrimitive(it))
                }
                if (custom != null) return closeCustom(final.word("input"))
                val parser = requireNotNull(arguments)
                final.word("arguments")?.takeIf { it.isNotEmpty() }?.let(parser::replace)
                val result = parser.finish()
                update("arguments", result.arguments)
                result.argumentsError?.let { update("argumentsError", JsonPrimitive(it)) }
            }
        }
        return null
    }

    companion object {
        fun create(item: JsonObject, index: Int, grammarProperties: Map<String, String>) = when (item.string("type")) {
            "message" -> ResponsesSlot(item, index, "text")
            "reasoning" -> ResponsesSlot(item, index, "thinking")
            "function_call" -> ResponsesSlot(item, index, "toolcall")
            "custom_tool_call" -> ResponsesSlot(item, index, "toolcall", grammarProperties[item.string("name")] ?: "input")
            else -> null
        }
    }
}

private fun JsonObject.word(key: String): String? {
    val element = this[key] ?: return null
    require(element is JsonPrimitive && element.isString)
    return element.content
}

/** Project a grammar tool's raw string as incremental JSON for existing tool consumers. */
internal class GrammarInput(
    private val property: String, initial: String, started: Boolean = false, closed: Boolean = false,
) {
    var input = initial
        private set
    var started = started
        private set
    var closed = closed
        private set
    val value get() = buildJsonObject { put(property, input) }

    fun append(delta: String): String? {
        require(!closed) { "grammar tool input for property \"$property\" changed after it was closed" }
        input += delta
        if (!started && input.isEmpty() || started && delta.isEmpty()) return null
        return if (started) JsonPrimitive(delta).toString().drop(1).dropLast(1)
        else {
            started = true
            value.toString().dropLast(2)
        }
    }

    fun close(final: String?): String? {
        if (closed) {
            require(final == null || final == input) {
                "grammar tool input for property \"$property\" changed after it was closed"
            }
            return null
        }
        require(final == null || final.startsWith(input)) {
            "grammar tool input for property \"$property\" changed non-monotonically"
        }
        val suffix = append(final?.drop(input.length).orEmpty())
        closed = true
        return if (started) suffix.orEmpty() + "\"}" else value.toString()
    }
}
