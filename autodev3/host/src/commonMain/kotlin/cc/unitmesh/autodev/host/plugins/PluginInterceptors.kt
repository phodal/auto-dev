package cc.unitmesh.autodev.host.plugins

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.host.awaitCallback
import cc.unitmesh.autodev.schema.validateToolArguments
import kotlinx.serialization.json.*

/** Host-facing tool events deliberately exclude model options, executable tools and prior messages. */
data class PluginToolCall(val toolName: String, val toolCallId: String, val input: JsonObject) {
    fun toJson() = buildJsonObject {
        put("type", "tool_call")
        put("toolName", toolName)
        put("toolCallId", toolCallId)
        put("input", input)
    }
}

data class PluginToolResult(val call: PluginToolCall, val result: ToolResult, val isError: Boolean) {
    fun toJson() = buildJsonObject {
        call.toJson().forEach { (key, value) -> put(key, value) }
        put("type", "tool_result")
        put("content", result.content)
        put("isError", isError)
        for (key in listOf("details", "structuredContent", "usage")) {
            result.fields[key]?.let { put(key, it) }
        }
    }
}

private val resultFields = setOf("content", "details", "structuredContent", "isError", "usage")

internal fun JsonObject.checkedOverride(): JsonObject? {
    val patch = filterKeys { it in resultFields }
    if (patch.isEmpty()) return null
    patch["content"]?.let { require(it is JsonArray) { "Expected tool_result content array" } }
    patch["isError"]?.let { require(it == JsonPrimitive(true) || it == JsonPrimitive(false)) { "Expected isError flag" } }
    patch["usage"]?.let { require(it is JsonObject) { "Expected tool_result usage object" } }
    return JsonObject(patch)
}

internal class PluginInterceptors {
    val before = mutableListOf<Subscription<suspend (PluginToolCall) -> BeforeTool?>>()
    val after = mutableListOf<Subscription<suspend (PluginToolResult) -> JsonObject?>>()

    fun clear() {
        before.clear()
        after.clear()
    }
}

private fun ToolInput.event(args: JsonObject) = PluginToolCall(call.name, call.id, args)

/** The host is the final policy on modified requests and the final redactor on presentation. */
internal fun ToolHooks.withPlugins(active: () -> PluginInterceptors): ToolHooks = copy(
    before = intercept@{ input ->
        var args = input.arguments
        // Copy live tool_call handlers first so a later peer still runs after unsubscribe.
        for (handler in active().before.liveSnapshot()) {
            if (input.signal.aborted) return@intercept BeforeTool(block = true, reason = "Operation aborted")
            val decision = input.signal.awaitCallback { handler(input.event(args)) } ?: continue
            if (decision.block) return@intercept decision
            decision.arguments?.let { args = it }
        }
        if (args == input.arguments) return@intercept before(input)
        // Mutating event.input cannot bypass the registered tool's schema or host authorization.
        val definition = input.context.tools.first { it.name == input.call.name }.declaration
        val validated = validateToolArguments(definition.name, definition.parameters, args)
        val decision = before(input.copy(arguments = validated)) ?: BeforeTool()
        decision.copy(arguments = decision.arguments ?: validated)
    },
    after = finish@{ input, outcome ->
        var current = outcome
        val event = input.event(input.arguments)
        // Parallel tools overlap after hooks. Each tool_result dispatch samples its own live handlers.
        for (handler in active().after.liveSnapshot()) {
            if (input.signal.aborted) break
            val patch = try {
                input.signal.awaitCallback { handler(PluginToolResult(event, current.result, current.isError)) }
            } catch (failure: ToolExecutionRefused) {
                if (input.signal.aborted) break
                throw failure
            } ?: continue
            current = current.applyOverride(patch)
        }
        val host = after(input, current)
        if (current === outcome) return@finish host
        if (host != null) current = current.applyOverride(host)
        // The tool already ran. Only project the transformed view, never replace its execution receipt.
        buildJsonObject {
            current.result.fields.forEach { (key, value) ->
                if (key in resultFields || key == "terminate") put(key, value)
            }
            put("isError", current.isError)
        }
    }
)
