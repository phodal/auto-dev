package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import kotlinx.serialization.json.*

enum class ExecutionMode { PARALLEL, SEQUENTIAL }
enum class QueueMode { ONE_AT_A_TIME, ALL }
enum class TurnAction { CONTINUE, END }

data class AgentContext(val messages: List<Message> = emptyList(), val tools: List<AgentTool> = emptyList())

data class ToolResult(val fields: JsonObject) {
    val content: JsonArray get() = fields["content"] as? JsonArray ?: JsonArray(emptyList())
    val terminate: Boolean get() = fields["terminate"] == JsonPrimitive(true)
    val isError: Boolean get() = fields["isError"] == JsonPrimitive(true)

    companion object {
        fun text(value: String, details: JsonElement = JsonObject(emptyMap())) = ToolResult(buildJsonObject {
            put("content", JsonArray(listOf(textBlock(value))))
            put("details", details)
        })
    }
}

typealias ToolUpdate = suspend (ToolResult) -> Unit

class AgentTool(
    val declaration: ToolDeclaration,
    val executionMode: ExecutionMode = ExecutionMode.PARALLEL,
    prepareArguments: (JsonElement) -> JsonElement = { it },
    val execute: suspend (id: String, arguments: JsonObject, signal: AbortSignal, update: ToolUpdate) -> ToolResult
) {
    // The loop validates the prepared value after checking a provider's parse error.
    val prepareRaw = prepareArguments
    val prepareArguments: (JsonElement) -> JsonObject = { raw ->
        prepareRaw(raw) as? JsonObject ?: error("Expected object arguments for ${declaration.name}")
    }
    val name: String get() = declaration.name
}

data class ToolInput(
    val context: AgentContext,
    val assistant: Message,
    val call: ToolCall,
    val arguments: JsonObject,
    val signal: AbortSignal,
    val parentToolCallId: String? = null
)

data class BeforeTool(
    val block: Boolean = false,
    val reason: String? = null,
    val terminate: Boolean = false,
    val arguments: JsonObject? = null
)

/** A host may decline execution or be unable to establish its outcome. Never present that as success. */
class ToolExecutionRefused(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

data class ToolOutcome(
    val call: ToolCall,
    val result: ToolResult,
    val isError: Boolean = result.isError,
    val durationMs: Long? = null,
    internal val refused: Boolean = false
) {
    fun message() = Message(buildJsonObject {
        put("role", "toolResult")
        put("toolCallId", call.id)
        put("toolName", call.name)
        put("content", result.content)
        result.fields["details"]?.let { put("details", it) }
        result.fields["usage"]?.let { put("usage", it) }
        put("isError", isError)
        durationMs?.let { put("durationMs", it) }
        put("timestamp", nowMs())
    })
}

data class ToolHooks(
    val before: suspend (ToolInput) -> BeforeTool? = { null },
    val after: suspend (ToolInput, ToolOutcome) -> JsonObject? = { _, _ -> null },
    val missing: (ToolCall) -> String? = { null },
    // Foreign-language hooks may edit the returned object in place before returning overrides.
    internal val snapshotResult: (ToolResult) -> ToolResult = { it },
    internal val argumentDiagnostic: ((JsonElement) -> String)? = null,
    // Session-specific capabilities live only inside the actual tool body.
    val aroundExecution: suspend (ToolInput, suspend () -> ToolResult) -> ToolResult = { _, run -> run() },
)

data class Turn(
    val message: Message,
    val toolResults: List<Message>,
    val context: AgentContext,
    val newMessages: List<Message>
)

data class TurnUpdate(
    val context: AgentContext? = null,
    val messages: List<Message> = emptyList(),
    val model: Model? = null,
    val thinkingLevel: String? = null
)

data class LoopConfig(
    val model: Model,
    val stream: ModelStream,
    val thinkingLevel: String = "off",
    val sessionId: String? = null,
    val options: JsonObject = JsonObject(emptyMap()),
    val toolExecution: ExecutionMode = ExecutionMode.PARALLEL,
    val hooks: ToolHooks = ToolHooks(),
    val transformContext: suspend (List<Message>, AbortSignal) -> List<Message> = { messages, _ -> messages },
    val convertToLlm: suspend (List<Message>) -> List<Message> = { messages -> messages.filter { it.isModelMessage } },
    val prepareRequest: suspend (AgentContext, Model, String, AbortSignal) -> TurnUpdate? = { _, _, _, _ -> null },
    val prepareNextTurn: suspend (Turn, AbortSignal) -> TurnUpdate? = { _, _ -> null },
    val finishTurn: suspend (Turn, AbortSignal) -> TurnAction? = { _, _ -> null },
    val steering: suspend () -> List<Message> = { emptyList() },
    val followUp: suspend () -> List<Message> = { emptyList() },
    // An injected Pi stream can settle a pre-cancelled request from an already buffered response.
    internal val forwardInitialAbort: Boolean = false,
    val prepareToolResult: (Message) -> Message = { it },
    val finalizeMessage: suspend (Message) -> Message = { it }
) {
    override fun toString() = "LoopConfig(model=$model, thinkingLevel=$thinkingLevel, toolExecution=$toolExecution)"
}

sealed interface AgentEvent {
    data object AgentStart : AgentEvent
    data object TurnStart : AgentEvent
    data class MessageStart(val message: Message) : AgentEvent
    data class MessageUpdate(val frame: AssistantFrame) : AgentEvent
    data class MessageEnd(val message: Message) : AgentEvent
    sealed interface ToolEvent : AgentEvent { val parentToolCallId: String? }
    data class ToolStart(val call: ToolCall, override val parentToolCallId: String? = null) : ToolEvent
    data class ToolUpdate(
        val call: ToolCall, val partial: ToolResult, override val parentToolCallId: String? = null
    ) : ToolEvent
    data class ToolEnd(val outcome: ToolOutcome, override val parentToolCallId: String? = null) : ToolEvent
    data class TurnEnd(val message: Message, val toolResults: List<Message>) : AgentEvent
    data class AgentEnd(val messages: List<Message>) : AgentEvent
}

typealias EventSink = suspend (AgentEvent) -> Unit
