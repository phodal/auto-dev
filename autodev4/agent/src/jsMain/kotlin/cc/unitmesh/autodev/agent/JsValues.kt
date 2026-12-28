package cc.unitmesh.autodev.agent

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.schema.isUndefinedValue
import cc.unitmesh.autodev.schema.jsArgumentDiagnostic
import cc.unitmesh.autodev.schema.undefinedValue
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.js.Promise
import kotlin.js.json

fun asObject(value: dynamic): JsonObject = asJson(value).jsonObject

// Copy containers, but reuse immutable strings. Re-escaping an entire transcript
// for every projection makes large image blocks dominate the cost of a turn.
fun asJs(value: JsonElement): dynamic = when (value) {
    JsonNull -> null
    is JsonPrimitive -> if (value.isString) value.content else JSON.parse<dynamic>(value.content)
    is JsonArray -> {
        val array = js("[]")
        for (item in value) array.push(asJs(item))
        array
    }
    is JsonObject -> {
        val entries = js("[]")
        for ((key, item) in value) entries.push(arrayOf<dynamic>(key, asJs(item)))
        // Preserve own properties such as "__proto__" without invoking prototype setters.
        js("Object").fromEntries(entries)
    }
}

internal fun copyJs(value: dynamic): dynamic = js("Object.assign({}, value)")
internal fun <T> mapJs(values: dynamic, convert: (dynamic) -> T): List<T> =
    if (values == null) emptyList() else List(values.length as Int) { convert(values[it]) }

// Normalize before Promise.await(), which cannot safely convert rejection with null or undefined.
internal fun hostFailure(failure: dynamic): Nothing {
    if (failure is Exception) throw failure
    val message = if (failure is Throwable) failure.message else null
    throw IllegalStateException(message ?: js("String")(failure) as String)
}

internal inline fun <T> hostCall(block: () -> T): T = try {
    block()
} catch (failure: dynamic) {
    hostFailure(failure)
}

suspend fun resolve(value: dynamic): dynamic {
    if (value == null || jsTypeOf(hostCall { value.then }) != "function") return value
    return Promise.resolve<dynamic>(value).catch<dynamic>(::hostFailure).await()
}

fun <T> startPromise(block: suspend CoroutineScope.() -> T): Promise<T> =
    CoroutineScope(Dispatchers.Default).promise(start = CoroutineStart.UNDISPATCHED, block = block)

internal fun queueMode(value: dynamic) = if (value == "all") QueueMode.ALL else QueueMode.ONE_AT_A_TIME
internal fun executionMode(value: dynamic) = if (value == "sequential") ExecutionMode.SEQUENTIAL else ExecutionMode.PARALLEL

/** Keep host objects (including callbacks) outside the serializable transcript. */
class JsValues(internal val nativeSignal: () -> dynamic) {
    private val references: dynamic = js("new WeakMap()")
    private val snapshots: dynamic = js("new WeakMap()")
    private val signals: dynamic = js("new WeakMap()")

    /** A nested invocation can be cancelled separately from other tools in the same batch. */
    suspend fun <T> withToolSignal(native: dynamic, block: suspend (AbortSignal) -> T): T {
        val signal = AbortSignal { native?.aborted == true }
        val onAbort: () -> Unit = { signal.abort() }
        if (native?.aborted == true) signal.abort()
        else native?.addEventListener("abort", onAbort, js("({ once: true })"))
        signals.set(signal, native)
        return try {
            block(signal)
        } finally {
            signals.delete(signal)
            native?.removeEventListener("abort", onAbort)
        }
    }

    private fun signalFor(signal: AbortSignal): dynamic = signals.get(signal) ?: nativeSignal()

    private fun <T : Any> remember(key: T, value: dynamic): T {
        references.set(key, value)
        return key
    }
    private fun original(key: Any, fields: JsonObject): dynamic {
        if (!references.has(key).unsafeCast<Boolean>()) references.set(key, asJs(fields))
        return references.get(key)
    }
    fun argumentJs(arguments: JsonElement): dynamic {
        if (arguments.isUndefinedValue()) return undefined
        if (references.has(arguments).unsafeCast<Boolean>()) return references.get(arguments)
        // Convert once per JsonElement so execute() and afterToolCall share mutations.
        // Keys are invocation-local snapshots, not structurally equal argument values.
        val converted = argumentValue(arguments)
        remember(arguments, converted)
        return converted
    }

    /** Bind the post-hook snapshot to the existing invocation, without retaining it between calls. */
    fun snapshotArguments(live: dynamic): JsonObject = remember(argumentObject(live), live)

    private fun rememberCall(fields: JsonObject, raw: dynamic): JsonObject {
        val args = fields["arguments"]
        if (args is JsonObject || args is JsonArray) remember(args, raw.arguments)
        return remember(fields, raw)
    }

    fun message(raw: dynamic): Message {
        // Projecting a branch recreates Message wrappers but preserves unedited field objects.
        val value = Message(remember(messageFields(raw), raw))
        // ToolCall wrappers are recreated when reading Message.calls. The block itself is stable.
        if (value.role == "assistant") (value.content as? JsonArray)?.forEachIndexed { index, block ->
            if (block is JsonObject && block.string("type") == "toolCall") rememberCall(block, raw.content[index])
        }
        return value
    }
    internal fun call(raw: dynamic) = ToolCall(rememberCall(callFields(raw), raw))
    private fun exportCall(call: ToolCall): dynamic {
        if (!references.has(call.fields).unsafeCast<Boolean>()) remember(call.fields, argumentValue(call.fields))
        return references.get(call.fields)
    }
    internal fun toolResult(value: ToolResult): dynamic = original(value, value.fields)
    fun messages(raw: dynamic): List<Message> = mapJs(raw, ::message)
    fun export(value: Message): dynamic = original(value.fields, value.fields)
    fun exports(list: List<Message>): dynamic = list.map { export(it) }.toTypedArray()
    fun model(raw: dynamic): Model = if (raw == null) Model("unknown", "unknown", "unknown")
        else remember(Model(asObject(raw)), raw)
    fun exportModel(value: Model): dynamic = original(value, value.fields)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun tool(raw: dynamic, requireContent: Boolean = false): AgentTool {
        fun snapshot(result: dynamic): ToolResult {
            val fields = asObject(result)
            require(!requireContent || fields["content"] is JsonArray) { "Expected ToolResult with a content array" }
            return remember(ToolResult(fields), result)
        }
        val declaration = ToolDeclaration(
            raw.name, raw.description as? String ?: "", schemaDocument(raw.parameters ?: json()),
            if (raw.constrainedSampling == null) null else Json.parseToJsonElement(JSON.stringify(raw.constrainedSampling))
        )
        val tool = AgentTool(declaration, executionMode(raw.executionMode), { arguments ->
            val original = argumentJs(arguments)
            val prepared = if (raw.prepareArguments == null) original else hostCall { raw.prepareArguments(original) }
            if (prepared === undefined) undefinedValue() else clonedArgumentDocument(prepared)
        }) { id, arguments, signal, update ->
            supervisorScope {
                var accepting = true
                val pending = mutableListOf<Deferred<Unit>>()
                val receive: (dynamic) -> Unit = { partial ->
                    if (accepting) {
                        val result = snapshot(partial)
                        val delivery = async(start = CoroutineStart.UNDISPATCHED) { update(result) }
                        // An inline observer failure must interrupt execute() at the callback site.
                        if (delivery.isCompleted) delivery.getCompletionExceptionOrNull()?.let { throw it }
                        else pending += delivery
                    }
                }
                try {
                    val args = argumentJs(arguments)
                    val result = resolve(hostCall { raw.execute(id, args, signalFor(signal), receive) })
                    snapshot(result)
                } finally {
                    accepting = false
                    pending.awaitAll()
                }
            }
        }
        return remember(tool, raw)
    }

    fun tools(raw: dynamic): List<AgentTool> = mapJs(raw) { tool(it) }
    fun context(raw: dynamic) = remember(AgentContext(messages(raw?.messages), tools(raw?.tools)), raw)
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

    private fun hookContext(value: AgentContext): dynamic {
        val saved = references.get(value)
        if (saved != null) return saved
        val view = exportContext(value)
        remember(value, view)
        return view
    }

    private fun input(value: ToolInput): dynamic = json(
        "assistantMessage" to export(value.assistant),
        "toolCall" to exportCall(value.call),
        "args" to argumentJs(value.arguments),
        "context" to hookContext(value.context)
    )
    fun hooks(options: dynamic) = ToolHooks(
        argumentDiagnostic = ::jsArgumentDiagnostic,
        before = { value ->
            if (options.beforeToolCall == null) null else {
                val jsInput = input(value)
                val args = jsInput.args
                val result = resolve(hostCall { options.beforeToolCall(jsInput, signalFor(value.signal)) })
                // Mutating args changes the invocation. Reassigning the hook's local field does not.
                BeforeTool(
                    result?.block == true, result?.reason as? String, result?.terminate == true,
                    snapshotArguments(args)
                )
            }
        },
        after = { value, outcome ->
            if (options.afterToolCall == null) null else {
                val jsInput = input(value)
                val result = toolResult(outcome.result)
                jsInput.result = result
                jsInput.isError = outcome.isError
                val changes = resolve(hostCall { options.afterToolCall(jsInput, signalFor(value.signal)) })
                // Capture in-place edits, including deletions, before applying returned overrides.
                snapshots.set(outcome.result, remember(ToolResult(asObject(result)), result))
                if (changes == null) null else asObject(changes)
            }
        },
        missing = { call ->
            if (options.missingToolError == null) null else hostCall { options.missingToolError(exportCall(call)) } as? String
        },
        snapshotResult = { value -> snapshots.get(value) ?: value }
    )

    fun outcome(value: ToolOutcome, event: Boolean = false): dynamic {
        val result: dynamic = json("result" to toolResult(value.result), "isError" to value.isError)
        if (event) {
            result.type = "tool_execution_end"
            result.toolCallId = value.call.id
            result.toolName = value.call.name
        } else result.toolCall = exportCall(value.call)
        value.durationMs?.let { result.durationMs = it.toDouble() }
        return result
    }

    private fun toolEvent(type: String, call: ToolCall): dynamic = json(
        "type" to type, "toolCallId" to call.id, "toolName" to call.name,
        "args" to exportCall(call).arguments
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
            event.partialResult = toolResult(value.partial)
            event
        }
        is AgentEvent.ToolEnd -> outcome(value.outcome, event = true)
        is AgentEvent.TurnEnd -> json("type" to "turn_end", "message" to export(value.message), "toolResults" to exports(value.toolResults))
        is AgentEvent.AgentEnd -> json("type" to "agent_end", "messages" to exports(value.messages))
    }
}
