package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import kotlin.js.json

/** Bind already-loaded host callbacks. Never evaluate plugin source in the shared runtime. */
internal class JsSessionExtensions(private val session: JsAgentSession, loaded: dynamic) {
    private val extensions = loaded.extensions.unsafeCast<Array<dynamic>>()
    private val runtime: dynamic = loaded.runtime
    private val context: dynamic = json(
        "cwd" to session.cwd,
        "sessionManager" to session.sessionManager,
        "getSystemPrompt" to { session.systemPrompt },
        "isIdle" to { !session.isStreaming },
        "hasPendingMessages" to { session.pendingMessageCount > 0 },
        "getContextUsage" to { session.getContextUsage() },
        "abort" to { session.abort() }
    )

    init {
        runtime.createContext = { context }
        runtime.getActiveTools = { session.getActiveToolNames() }
        runtime.getSessionName = { session.sessionManager.getSessionName() }
        runtime.setSessionName = { name: String -> session.sessionManager.appendSessionInfo(name) }
        runtime.appendEntry = { name: String, data: dynamic -> session.sessionManager.appendCustomEntry(name, data) }
        runtime.setLabel = { id: String, name: dynamic -> session.sessionManager.appendLabelChange(id, name) }
        runtime.sendUserMessage = { content: dynamic, options: dynamic ->
            val parts = if (content is String) emptyList() else content.unsafeCast<Array<dynamic>>().toList()
            val text = content as? String ?: parts.filter { it.type == "text" }.joinToString("\n") { it.text as String }
            val params = json(
                "source" to "extension",
                "images" to parts.filter { it.type == "image" }.toTypedArray(),
                "streamingBehavior" to (options?.deliverAs ?: "steer")
            )
            session.prompt(text, params).catch { failure ->
                if (runtime.reportError != null) runtime.reportError(json(
                    "event" to "sendUserMessage", "error" to failure.message
                )) else session.reportExtensionError(failure.message)
                "handled"
            }
        }
    }

    private fun handlers(type: String): List<dynamic> = extensions.flatMap { extension ->
        val functions = extension.handlers.get(type)
        if (functions == null) emptyList() else functions.unsafeCast<Array<dynamic>>().toList()
    }

    private suspend fun fire(event: dynamic): dynamic {
        var merged: dynamic = undefined
        for (handler in handlers(event.type)) {
            val result = resolve(handler(event, context)) ?: continue
            merged = result
            if (result.block == true || result.action == "handled") break
            if (event.type == "input" && result.action == "transform") {
                if (result.text != null) event.text = result.text
                if (result.images != null) event.images = result.images
            }
        }
        return merged
    }

    private fun emit(event: dynamic) = startPromise { fire(event) }

    private fun input(text: String, images: dynamic, source: String, delivery: dynamic) = startPromise {
        val event = json("type" to "input", "text" to text, "images" to images,
            "source" to source, "streamingBehavior" to delivery).asDynamic()
        val result = fire(event)
        if (result?.action == "handled") result else json("text" to event.text, "images" to event.images)
    }

    private fun beforeAgentStart(trigger: dynamic, system: dynamic) = startPromise {
        val additions = js("[]")
        val event = js("Object").assign(json("type" to "before_agent_start", "systemPromptOptions" to system), trigger)
        for (handler in handlers("before_agent_start")) {
            val result = resolve(handler(event, context))
            if (result?.message != null) additions.push(result.message)
            if (result?.systemPromptOptions != null) event.systemPromptOptions = result.systemPromptOptions
            if (result?.systemPrompt != null) event.systemPromptOptions.forceSystemPrompt = result.systemPrompt
        }
        json("messages" to additions, "systemPromptOptions" to event.systemPromptOptions)
    }

    fun runner(): dynamic = json(
        "hasHandlers" to { name: String -> handlers(name).isNotEmpty() },
        "emit" to ::emit, "emitMessageEnd" to ::emit, "emitToolCall" to ::emit,
        "emitInput" to ::input, "emitBeforeAgentStart" to ::beforeAgentStart,
        "invalidate" to { if (runtime.invalidate != null) runtime.invalidate() }
    )
}
