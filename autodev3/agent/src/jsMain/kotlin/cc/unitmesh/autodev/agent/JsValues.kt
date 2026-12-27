package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.js.Promise
import kotlin.js.json

fun asObject(value: dynamic): JsonObject = Json.parseToJsonElement(JSON.stringify(value)).jsonObject
fun asJs(value: JsonElement): dynamic = JSON.parse<dynamic>(value.toString())
internal fun copyJs(value: dynamic): dynamic = js("Object.assign({}, value)")
internal fun <T> mapJs(values: dynamic, convert: (dynamic) -> T): List<T> =
    if (values == null) emptyList() else List(values.length as Int) { convert(values[it]) }

// A native JavaScript Error is not a Kotlin Exception. Normalize both thrown and rejected values.
internal inline fun <T> hostCall(block: () -> T): T = try {
    block()
} catch (failure: dynamic) {
    if (failure is Exception) throw failure
    throw IllegalStateException(failure?.message as? String ?: js("String")(failure) as String)
}

suspend fun resolve(value: dynamic): dynamic {
    if (value == null || jsTypeOf(value.then) != "function") return value
    return hostCall { value.unsafeCast<Promise<dynamic>>().await() }
}

fun <T> startPromise(block: suspend CoroutineScope.() -> T): Promise<T> =
    CoroutineScope(Dispatchers.Default).promise(start = CoroutineStart.UNDISPATCHED, block = block)

internal fun queueMode(value: dynamic) = if (value == "all") QueueMode.ALL else QueueMode.ONE_AT_A_TIME
internal fun executionMode(value: dynamic) = if (value == "sequential") ExecutionMode.SEQUENTIAL else ExecutionMode.PARALLEL

/** Keep host objects (including callbacks) outside the serializable transcript. */
class JsValues(internal val nativeSignal: () -> dynamic) {
    private val references: dynamic = js("new WeakMap()")

    private fun <T : Any> remember(key: T, value: dynamic): T {
        references.set(key, value)
        return key
    }
    private fun original(key: Any, fields: JsonObject): dynamic {
        if (!references.has(key).unsafeCast<Boolean>()) references.set(key, asJs(fields))
        return references.get(key)
    }

    fun message(raw: dynamic): Message = remember(Message(asObject(raw)), raw)
    fun messages(raw: dynamic): List<Message> = mapJs(raw, ::message)
    fun export(value: Message): dynamic = original(value, value.fields)
    fun exports(list: List<Message>): dynamic = list.map { export(it) }.toTypedArray()
    fun model(raw: dynamic): Model = if (raw == null) Model("unknown", "unknown", "unknown")
        else remember(Model(asObject(raw)), raw)
    fun exportModel(value: Model): dynamic = original(value, value.fields)

    fun tool(raw: dynamic): AgentTool {
        val declaration = ToolDeclaration(
            raw.name, raw.description as? String ?: "", asObject(raw.parameters ?: json()),
            if (raw.constrainedSampling == null) null else Json.parseToJsonElement(JSON.stringify(raw.constrainedSampling))
        )
        val tool = AgentTool(declaration, executionMode(raw.executionMode), { arguments ->
            if (raw.prepareArguments == null) arguments else asObject(hostCall { raw.prepareArguments(asJs(arguments)) })
        }) { id, arguments, _, update ->
            coroutineScope {
                var accepting = true
                val receive: (dynamic) -> Unit = { partial ->
                    if (accepting) {
                        val result = ToolResult(asObject(partial))
                        launch(start = CoroutineStart.UNDISPATCHED) { update(result) }
                    }
                }
                try {
                    val result = resolve(hostCall { raw.execute(id, asJs(arguments), nativeSignal(), receive) })
                    ToolResult(asObject(result))
                } finally {
                    accepting = false
                }
            }
        }
        return remember(tool, raw)
    }

    fun tools(raw: dynamic): List<AgentTool> = mapJs(raw, ::tool)
    fun context(raw: dynamic) = AgentContext(messages(raw?.messages), tools(raw?.tools))
    fun exportContext(value: AgentContext): dynamic = json(
        "messages" to exports(value.messages),
        "tools" to value.tools.map { references.get(it) }.toTypedArray()
    )
    fun turn(value: Turn): dynamic = json(
        "message" to export(value.message),
        "toolResults" to exports(value.toolResults),
        "context" to exportContext(value.context),
        "newMessages" to exports(value.newMessages)
    )

    fun update(raw: dynamic): TurnUpdate? {
        if (raw == null) return null
        return TurnUpdate(
            if (raw.context == null) null else context(raw.context),
            messages(raw.messages),
            if (raw.model == null) null else model(raw.model),
            raw.thinkingLevel as? String
        )
    }

    private fun input(value: ToolInput): dynamic = json(
        "assistantMessage" to export(value.assistant),
        "toolCall" to asJs(value.call.fields),
        "args" to asJs(value.arguments),
        "context" to exportContext(value.context)
    )
    fun hooks(options: dynamic) = ToolHooks(
        before = { value ->
            if (options.beforeToolCall == null) null else {
                val jsInput = input(value)
                val result = resolve(hostCall { options.beforeToolCall(jsInput, nativeSignal()) })
                BeforeTool(result?.block == true, result?.reason as? String, result?.terminate == true, asObject(jsInput.args))
            }
        },
        after = { value, outcome ->
            if (options.afterToolCall == null) null else {
                val jsInput = input(value)
                jsInput.result = asJs(outcome.result.fields)
                jsInput.isError = outcome.isError
                val changes = resolve(hostCall { options.afterToolCall(jsInput, nativeSignal()) })
                if (changes == null) null else asObject(changes)
            }
        },
        missing = { call ->
            if (options.missingToolError == null) null else options.missingToolError(asJs(call.fields)) as? String
        }
    )

    fun outcome(value: ToolOutcome, event: Boolean = false): dynamic {
        val result: dynamic = json("result" to asJs(value.result.fields), "isError" to value.isError)
        if (event) {
            result.type = "tool_execution_end"
            result.toolCallId = value.call.id
            result.toolName = value.call.name
        } else result.toolCall = asJs(value.call.fields)
        value.durationMs?.let { result.durationMs = it.toDouble() }
        return result
    }

    private fun toolEvent(type: String, call: ToolCall): dynamic = json(
        "type" to type, "toolCallId" to call.id, "toolName" to call.name,
        "args" to asJs(call.fields["arguments"] ?: JsonNull)
    )
    fun event(value: AgentEvent): dynamic = when (value) {
        AgentEvent.AgentStart -> json("type" to "agent_start")
        AgentEvent.TurnStart -> json("type" to "turn_start")
        is AgentEvent.MessageStart -> json("type" to "message_start", "message" to export(value.message))
        is AgentEvent.MessageEnd -> json("type" to "message_end", "message" to export(value.message))
        is AgentEvent.MessageUpdate -> json(
            "type" to "message_update",
            "message" to export(value.frame.partial),
            "assistantMessageEvent" to asJs(value.frame.fields)
        )
        is AgentEvent.ToolStart -> toolEvent("tool_execution_start", value.call)
        is AgentEvent.ToolUpdate -> {
            val event = toolEvent("tool_execution_update", value.call)
            event.partialResult = asJs(value.partial.fields)
            event
        }
        is AgentEvent.ToolEnd -> outcome(value.outcome, event = true)
        is AgentEvent.TurnEnd -> json("type" to "turn_end", "message" to export(value.message), "toolResults" to exports(value.toolResults))
        is AgentEvent.AgentEnd -> json("type" to "agent_end", "messages" to exports(value.messages))
    }
}
