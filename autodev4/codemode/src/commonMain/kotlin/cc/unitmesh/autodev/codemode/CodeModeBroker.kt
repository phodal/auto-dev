package cc.unitmesh.autodev.codemode

import cc.unitmesh.autodev.agent.AgentContext
import cc.unitmesh.autodev.agent.AgentEvent
import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.ToolHooks
import cc.unitmesh.autodev.agent.ToolOutcome
import cc.unitmesh.autodev.agent.ToolResult
import cc.unitmesh.autodev.agent.ToolUpdate
import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.ToolCall
import cc.unitmesh.autodev.ai.contentText
import cc.unitmesh.autodev.coding.nested.AgentNestedToolCallHost
import cc.unitmesh.autodev.coding.nested.NestedToolCallHost
import cc.unitmesh.autodev.coding.nested.NestedToolCallRunner
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

const val CODEMODE_TOOL = "codemode"

/**
 * Phase 1 guest policy. Discovery and nested calls share this filter so a
 * script can only see and invoke tools the session currently allows.
 */
data class CodeModePolicy(
    val allowed: (String) -> Boolean,
    val blockedNames: Set<String> = setOf(CODEMODE_TOOL),
    val denyReason: (String) -> String = { name ->
        if (name in setOf(CODEMODE_TOOL)) "Code Mode cannot invoke $name from a guest script"
        else "Code Mode Phase 1 rejects tool $name"
    }
) {
    fun allows(name: String) = name !in blockedNames && allowed(name)
}

/**
 * Routes every guest tool call through [NestedToolCallRunner] and the bound
 * host tools. Authorization, receipts, schema checks, and hooks stay on that
 * path. The broker never executes a tool itself.
 */
class CodeModeBroker(
    private val nested: NestedToolCallRunner,
    private val tools: () -> List<AgentTool>,
    private val policy: CodeModePolicy
) {
    fun allowedTools(): List<GuestToolSpec> = tools().mapNotNull { tool ->
        if (!policy.allows(tool.name)) null
        else GuestToolSpec(tool.name, tool.declaration.description, tool.declaration.parameters)
    }

    fun guestHost(parentToolCallId: String, signal: AbortSignal): CodeModeGuestHost {
        val discovery = CodeModeDiscovery { allowedTools() }
        return object : CodeModeGuestHost {
            override suspend fun callTool(name: String, args: JsonElement): JsonElement {
                // Nested execution already ran session before/after hooks. Select the guest
                // payload from that overridden outcome so redaction cannot be skipped.
                val outcome = nested.execute(parentToolCallId, name, args, signal)
                if (outcome.isError) error(outcomeText(outcome))
                return toolValue(outcome)
            }

            override suspend fun discover(name: String, args: JsonElement) = discovery.answer(name, args)
        }
    }

    companion object {
        fun nestedHost(
            tools: () -> List<AgentTool>,
            messages: () -> List<Message>,
            policy: CodeModePolicy,
            hooks: (parentToolCallId: String) -> ToolHooks = { ToolHooks() }
        ): NestedToolCallHost {
            val inner = AgentNestedToolCallHost(
                context = { AgentContext(messages(), tools()) },
                getTools = tools,
                hooks = hooks
            )
            return object : NestedToolCallHost {
                override fun isSequential(name: String) = inner.isSequential(name)

                override suspend fun runToolCall(
                    call: ToolCall,
                    parentToolCallId: String,
                    signal: AbortSignal,
                    update: ToolUpdate
                ): ToolOutcome {
                    if (!policy.allows(call.name)) {
                        return ToolOutcome(call, ToolResult.text(policy.denyReason(call.name)), isError = true)
                    }
                    return inner.runToolCall(call, parentToolCallId, signal, update)
                }

                override suspend fun emit(parentToolCallId: String, event: AgentEvent) =
                    inner.emit(parentToolCallId, event)
            }
        }
    }
}

internal fun outcomeText(outcome: ToolOutcome) = contentText(outcome.result.content).ifBlank {
    if (outcome.isError) "Tool ${outcome.call.name} failed" else ""
}

internal fun toolValue(outcome: ToolOutcome): JsonElement {
    outcome.result.fields["structuredContent"]?.let { return it }
    return JsonPrimitive(contentText(outcome.result.content))
}

internal fun jsonArgs(args: JsonElement) = if (args is JsonObject) args else JsonObject(emptyMap())
