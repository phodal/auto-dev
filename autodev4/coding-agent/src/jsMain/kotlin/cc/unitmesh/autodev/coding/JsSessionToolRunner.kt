package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.coding.nested.AgentNestedToolCallHost
import cc.unitmesh.autodev.coding.nested.NestedToolCallRunner
import cc.unitmesh.autodev.coding.usage.combineUsage
import kotlin.js.json
import kotlinx.serialization.json.*

/** Supply execution context per invocation. Nested calls share the session's validation, hooks and signal. */
internal class JsSessionToolRunner(
    private val session: JsAgentSession,
    private val tools: JsSessionTools,
    private val config: LoopConfig,
    private val notify: suspend (dynamic) -> Unit
) {
    private val agent get() = session.agent
    private val runner get() = session.extensionRunner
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
                val context = json(
                    "cwd" to session.cwd, "sessionManager" to session.sessionManager,
                    "model" to session.model, "thinkingLevel" to session.thinkingLevel,
                    "getSystemPrompt" to { session.systemPrompt },
                    "getContextUsage" to { session.getContextUsage() },
                    "executeTool" to { name: String, arguments: dynamic, options: dynamic ->
                        startPromise {
                            val current = agent.core.signal
                            check(live && current != null) { "The parent tool call is no longer active" }
                            val input = Json.parseToJsonElement(JSON.stringify(arguments ?: json()))
                            val result = nested.execute(id, name, input, current) { partial ->
                                if (options?.onUpdate != null) resolve(options.onUpdate(asJs(partial.fields)))
                            }
                            agent.values.outcome(result)
                        }
                    }
                )
                try {
                    session.normalizeToolResult(resolve(definition.execute(id, args, signal, update, context)))
                } finally {
                    live = false
                }
            }
        }
        wrapper
    }.toTypedArray()

    fun hooks(parent: String? = null) = config.hooks.copy(
        before = { input ->
            val decision = config.hooks.before(input)
            if (decision?.block == true || runner?.emitToolCall == null ||
                (runner.hasHandlers != null && runner.hasHandlers("tool_call") == false)) decision
            else {
                val arguments = asJs(decision?.arguments ?: input.arguments)
                val event = json("type" to "tool_call", "toolName" to input.call.name,
                    "toolCallId" to input.call.id, "input" to arguments)
                if (parent != null) event["parentToolCallId"] = parent
                val response = resolve(runner.emitToolCall(event))
                BeforeTool(response?.block == true, response?.reason as? String, response?.terminate == true, asObject(arguments))
            }
        },
        after = { input, outcome ->
            val first = config.hooks.after(input, outcome)
            if (runner?.emit == null || (runner.hasHandlers != null && runner.hasHandlers("tool_result") == false)) first
            else {
                val event = js("Object").assign(json("isError" to outcome.isError),
                    asJs(outcome.result.fields), first?.let(::asJs), json(
                        "type" to "tool_result", "toolCallId" to input.call.id,
                        "toolName" to input.call.name, "input" to asJs(input.arguments)
                    ))
                if (parent != null) event.parentToolCallId = parent
                val patch = resolve(runner.emit(event))
                if (patch == null) first else JsonObject(first.orEmpty() + asObject(patch))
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

    fun withNestedCalls(message: Message): Message {
        if (message.role != "toolResult") return message
        val id = message.fields.string("toolCallId") ?: return message
        val record = nested.takeRecord(id) ?: return message
        val fields = message.fields.toMutableMap()
        record.calls?.let { fields["nestedCalls"] = it }
        record.usage?.let { fields["usage"] = combineUsage(fields["usage"] as? JsonObject, it) }
        return Message(JsonObject(fields))
    }

    fun clear() = nested.clear()
}
