package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.agent.AgentEvent
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.ToolCall
import cc.unitmesh.autodev.ai.contentText
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.host.Authorizer
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.Operation
import cc.unitmesh.autodev.host.Permission
import com.agentclientprotocol.agent.client
import com.agentclientprotocol.common.notify
import com.agentclientprotocol.model.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private fun kind(name: String) = when (name) {
    "read" -> ToolKind.READ
    "ls", "find", "grep" -> ToolKind.SEARCH
    "edit", "write" -> ToolKind.EDIT
    "bash" -> ToolKind.EXECUTE
    else -> ToolKind.OTHER
}

private fun title(name: String, args: JsonElement?): String {
    val key = if (name == "bash") "command" else "path"
    val detail = (args as? JsonObject)?.string(key) ?: return name
    return name + " " + terminal(detail).replace('\n', ' ').take(240)
}

private fun content(value: JsonElement): List<ToolCallContent> {
    val text = contentText(value)
    return if (text.isEmpty()) emptyList() else listOf(ToolCallContent.Content(ContentBlock.Text(text)))
}

/** Each session has its own update sequence. Provider ids can recur in later requests. */
internal class AcpUpdates : Authorizer {
    private val sequence = AtomicLong()
    private val calls = ConcurrentHashMap<String, ToolCallId>()
    private var streamed = false

    private fun start(call: ToolCall): SessionUpdate {
        val id = ToolCallId("call-" + sequence.incrementAndGet())
        calls[call.id] = id
        val args = call.fields["arguments"]
        return SessionUpdate.ToolCall(
            id, title(call.name, args), kind(call.name), ToolCallStatus.IN_PROGRESS, rawInput = args
        )
    }

    private fun finish(id: String, body: JsonElement, failed: Boolean): SessionUpdate? =
        calls.remove(id)?.let {
            SessionUpdate.ToolCallUpdate(
                it, status = if (failed) ToolCallStatus.FAILED else ToolCallStatus.COMPLETED,
                content = content(body), rawOutput = body
            )
        }

    private fun assistant(text: String) = SessionUpdate.AgentMessageChunk(ContentBlock.Text(text))

    suspend fun event(event: AgentEvent) {
        val update = when (event) {
            is AgentEvent.MessageStart -> {
                if (event.message.role == "assistant") streamed = false
                null
            }
            is AgentEvent.MessageUpdate -> {
                if (event.frame.type != "text_delta") return
                val text = event.frame.fields.string("delta")?.takeIf { it.isNotEmpty() } ?: return
                streamed = true
                assistant(text)
            }
            is AgentEvent.MessageEnd -> event.message.takeIf {
                it.role == "assistant" && !streamed && it.text.isNotEmpty()
            }?.let { assistant(it.text) }
            is AgentEvent.ToolStart -> start(event.call)
            is AgentEvent.ToolUpdate -> calls[event.call.id]?.let {
                SessionUpdate.ToolCallUpdate(it, status = ToolCallStatus.IN_PROGRESS, content = content(event.partial.content))
            }
            is AgentEvent.ToolEnd -> with(event.outcome) { finish(call.id, result.content, isError) }
            else -> null
        }
        if (update != null) currentCoroutineContext().client.notify(update)
    }

    /** A client can only narrow the capabilities the launcher chose to register. */
    override suspend fun authorize(operation: Operation): Permission {
        if (operation.effect == Effect.READ) return Permission.Allow
        val deny = Permission.Deny(label("acpDenied"))
        val id = calls[operation.key.callId] ?: return deny
        val name = operation.toolName
        val args = operation.arguments
        val request = SessionUpdate.ToolCallUpdate(
            id, title(name, args), kind(name), ToolCallStatus.PENDING, rawInput = args
        )
        val once = PermissionOptionId("allow_once")
        val choices = listOf(
            PermissionOption(PermissionOptionId("reject_once"), label("acpRejectOnce"), PermissionOptionKind.REJECT_ONCE),
            PermissionOption(once, label("acpAllowOnce"), PermissionOptionKind.ALLOW_ONCE)
        )
        val result = withTimeoutOrNull(120_000) {
            currentCoroutineContext().client.requestPermissions(request, choices).outcome
        }
        return when {
            result is RequestPermissionOutcome.Selected && result.optionId == once -> Permission.Allow
            result == RequestPermissionOutcome.Cancelled -> Permission.Deny(label("acpCancelled"))
            else -> deny
        }
    }

    /** No request or tool is submitted during replay. Only the chosen branch is displayed. */
    suspend fun replay(history: List<Message>) {
        val client = currentCoroutineContext().client
        for (message in history) when (message.role) {
            "user" -> client.notify(SessionUpdate.UserMessageChunk(ContentBlock.Text(message.text)))
            "assistant" -> {
                if (message.text.isNotEmpty()) client.notify(assistant(message.text))
                for (call in message.calls) client.notify(start(call))
            }
            "toolResult" -> {
                val id = message.fields.string("toolCallId") ?: continue
                finish(id, message.content, message.fields["isError"] == JsonPrimitive(true))?.let { client.notify(it) }
            }
        }
        reset()
    }

    fun reset() {
        streamed = false
        calls.clear()
    }
}
