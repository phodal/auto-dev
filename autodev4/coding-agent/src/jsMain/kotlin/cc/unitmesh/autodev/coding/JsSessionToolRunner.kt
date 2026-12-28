package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.schema.valueToJson
import cc.unitmesh.autodev.coding.nested.AgentNestedToolCallHost
import cc.unitmesh.autodev.coding.nested.NestedToolCallRunner
import kotlin.js.json
import kotlinx.serialization.json.*

/** Supply execution context per invocation. Nested calls share session validation and hooks. */
internal class JsSessionToolRunner(
    private val session: JsAgentSession,
    private val tools: JsSessionTools,
    private val config: LoopConfig,
    private val notify: suspend (dynamic) -> Unit
) {
    private val agent get() = session.agent
    private val runner get() = session.extensionRunner

    // Never expose an executable callback that bypasses nested validation and the parent's lifetime.
    private fun callableView(): Array<dynamic> {
        val names = tools.callable.toSet()
        return tools.info().filter { it.name in names }.toTypedArray()
    }

    private val invoking = mutableMapOf<String, dynamic>()
    private val fallbackModels by lazy { JsSessionModelRegistry(session.modelRuntime, {}) }

    private fun registryView(): dynamic {
        val host = runner
        if (host?.createContext != null) {
            val registry = host.createContext().modelRegistry
            if (registry != null) return registry
        }
        return fallbackModels.view
    }

    fun createToolContext(context: dynamic, id: String, signal: dynamic, guard: () -> Unit): dynamic {
        val view = js("Object").create(context)
        val owner = invoking[id]
        js("Object").defineProperties(view, json(
            "tools" to json("get" to { guard(); callableView() }),
            "signal" to json("value" to signal),
            "executeTool" to json("value" to { name: String, args: dynamic, options: dynamic ->
                startPromise {
                    guard()
                    if (owner == null || owner !== invoking[id]) json(
                        "toolCall" to json("type" to "toolCall", "id" to "$id/0", "name" to name, "arguments" to json()),
                        "result" to asJs(ToolResult.text("Nested tool calls are not available in this context").fields),
                        "isError" to true
                    ) else resolve(owner(name, args, options))
                }
            })
        ))
        return view
    }

    // Reuse the extension runner context when present so tools see the same session runtime.
    private fun invocationContext(id: String, signal: dynamic, active: () -> Unit, executeTool: dynamic): dynamic {
        val host = runner
        val shared = if (host?.createToolContext != null) host.createToolContext(id, signal) else null
        val context = if (shared != null) js("Object").create(shared) else json(
            "cwd" to session.cwd,
            "sessionManager" to sessionView(session.sessionManager, active),
            "getSystemPrompt" to { session.systemPrompt },
            "getContextUsage" to { session.getContextUsage() }
        )
        val registry = guardedContext(registryView(), active)
        js("Object").defineProperties(context, json(
            "model" to json("get" to { active(); publicModel(session.model) }, "enumerable" to true, "configurable" to true),
            "thinkingLevel" to json("get" to { active(); session.thinkingLevel }, "enumerable" to true, "configurable" to true),
            "signal" to json("value" to signal, "enumerable" to true, "configurable" to true),
            "executeTool" to json("value" to executeTool, "enumerable" to true, "configurable" to true),
            "tools" to json("get" to { active(); callableView() }, "enumerable" to true, "configurable" to true),
            "modelRegistry" to json("get" to { active(); registry }, "enumerable" to true, "configurable" to true)
        ))
        return context
    }

    private val nested = NestedToolCallRunner(AgentNestedToolCallHost(
        context = { with(agent.core.state) { AgentContext(messages, this.tools) } },
        getTools = { agent.values.tools(bind(tools.callable.map(tools::definition).toTypedArray())) },
        sequential = { config.toolExecution == ExecutionMode.SEQUENTIAL },
        hooks = { parent -> hooks(parent) },
        onEvent = { parent, event ->
            val raw = agent.values.event(event)
            raw.parentToolCallId = parent
            notify(raw)
        }
    ))

    fun bind(selected: Array<dynamic>): Array<dynamic> = selected.map { definition ->
        val wrapper = js("Object").assign(json(), definition)
        wrapper.execute = { id: String, args: dynamic, signal: dynamic, update: dynamic ->
            startPromise {
                var live = true
                fun active() {
                    check(live) { "The parent tool call is no longer active" }
                }
                val executeTool = { name: String, arguments: dynamic, options: dynamic ->
                    startPromise {
                        active()
                        check(agent.core.signal != null) { "The parent tool call is no longer active" }
                        val child = options?.signal
                        val linked = when {
                            child == null || child === signal -> signal
                            signal == null -> child
                            else -> js("AbortSignal").any(arrayOf(signal, child))
                        }
                        agent.values.withToolSignal(linked) { kmp ->
                            val input = nestedArguments(arguments)
                            val result = nested.execute(id, name, input, kmp) { partial ->
                                if (options?.onUpdate != null) resolve(options.onUpdate(asJs(partial.fields)))
                            }
                            agent.values.outcome(result)
                        }
                    }
                }
                invoking[id] = executeTool
                try {
                    val context = invocationContext(id, signal, ::active, executeTool)
                    session.normalizeToolResult(resolve(definition.execute(id, args, signal, update, context)))
                } finally {
                    invoking.remove(id)
                    live = false
                }
            }
        }
        wrapper
    }.toTypedArray()

    private fun listening(name: String): Boolean {
        val host = runner ?: return false
        val emit = if (name == "tool_call") host.emitToolCall else host.emitToolResult ?: host.emit
        return emit != null && (host.hasHandlers == null || host.hasHandlers(name) != false)
    }

    private fun callEvent(input: ToolInput, arguments: dynamic, parent: String?): dynamic {
        val event: dynamic = json(
            "type" to "tool_call", "toolName" to input.call.name,
            "toolCallId" to input.call.id, "input" to arguments
        )
        if (parent != null) event.parentToolCallId = parent
        return event
    }

    // Match Pi: omit structuredContent unless the property is present, including an explicit null.
    private fun resultEvent(input: ToolInput, outcome: ToolOutcome, parent: String?): dynamic {
        val fields = outcome.result.fields
        val event: dynamic = json(
            "type" to "tool_result", "toolName" to input.call.name, "toolCallId" to input.call.id,
            "input" to agent.values.argumentJs(input.arguments),
            "content" to asJs(fields["content"] ?: JsonArray(emptyList())),
            "details" to (fields["details"]?.let(::asJs) ?: undefined),
            "isError" to outcome.isError,
            "usage" to (fields["usage"]?.let(::asJs) ?: undefined)
        )
        if ("structuredContent" in fields) event.structuredContent = asJs(fields.getValue("structuredContent"))
        if (parent != null) event.parentToolCallId = parent
        return event
    }

    private fun presented(outcome: ToolOutcome): JsonObject = buildJsonObject {
        val fields = outcome.result.fields
        put("content", fields["content"] ?: JsonArray(emptyList()))
        fields["details"]?.let { put("details", it) }
        fields["usage"]?.let { put("usage", it) }
        if ("structuredContent" in fields) put("structuredContent", fields.getValue("structuredContent"))
        fields["terminate"]?.let { put("terminate", it) }
        put("isError", outcome.isError)
    }

    fun hooks(parent: String? = null) = config.hooks.copy(
        before = { input ->
            var args = input.arguments
            if (listening("tool_call")) {
                val live = agent.values.argumentJs(args)
                val response = resolve(runner.emitToolCall(callEvent(input, live, parent)))
                args = agent.values.snapshotArguments(live)
                if (response?.block == true) {
                    BeforeTool(true, response.reason as? String, response.terminate == true, args)
                } else {
                    val decision = config.hooks.before(if (args == input.arguments) input else input.copy(arguments = args))
                    when {
                        decision == null -> if (args == input.arguments) null else BeforeTool(arguments = args)
                        decision.arguments != null -> decision
                        else -> decision.copy(arguments = args)
                    }
                }
            } else config.hooks.before(input)
        },
        after = { input, outcome ->
            if (!listening("tool_result")) config.hooks.after(input, outcome)
            else {
                var current = outcome
                val emit = runner.emitToolResult ?: runner.emit
                val patch = resolve(emit(resultEvent(input, outcome, parent)))
                if (patch != null) current = current.applyOverride(asObject(patch))
                presented(config.hooks.afterResult(input, current))
            }
        },
        missing = { call ->
            val error = if (parent != null) null else tools.directCallError(call.name) { kind, message ->
                if (runner?.emitError != null) runner.emitError(json("event" to kind, "error" to message))
                else session.reportExtensionError(message)
            }
            error ?: config.hooks.missing(call)
        }
    )

    fun withNestedCalls(message: Message) = nested.attach(message)

    fun clear() = nested.clear()
}

/** Keep JS-only argument values until schema validation; recording sanitizes a separate copy. */
private fun nestedArguments(arguments: dynamic): JsonElement =
    if (arguments == null || arguments === undefined) JsonObject(emptyMap()) else valueToJson(arguments)
