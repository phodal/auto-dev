package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import cc.unitmesh.autodev.ai.Transcript
import cc.unitmesh.autodev.coding.session.JsSessionManager
import kotlin.js.json

/** Bind already-loaded host callbacks. Never evaluate plugin source in the shared runtime. */
internal class JsSessionExtensions(private val session: JsAgentSession, loaded: dynamic) {
    private val extensions = loaded.extensions.unsafeCast<Array<dynamic>>()
    private val runtime: dynamic = loaded.runtime
    private val errors = mutableSetOf<dynamic>()
    private var valid = true
    private fun guard() {
        if (valid) return
        if (runtime?.assertActive != null) runtime.assertActive()
        error("Extension runner is stale")
    }

    private val context = sessionContext(session, ::guard)

    init {
        runtime.createContext = { context }
        runtime.getActiveTools = { session.getActiveToolNames() }
        runtime.getThinkingLevel = { session.thinkingLevel }
        runtime.setThinkingLevel = { level: String -> session.setThinkingLevel(level) }
        runtime.setModel = { model: dynamic ->
            startPromise {
                try {
                    resolve(session.setModel(model))
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }
        runtime.getAllTools = { session.getAllTools() }
        runtime.getSettings = { session.settingsManager?.getSettings() ?: json() }
        runtime.setActiveTools = { names: Array<String> -> session.setActiveToolsByName(names) }
        runtime.refreshTools = { session.refreshTools() }
        runtime.getSessionName = { session.sessionManager.getSessionName() }
        runtime.setSessionName = { name: String -> session.setSessionName(name) }
        runtime.appendEntry = { name: String, data: dynamic ->
            guard()
            val id = session.sessionManager.appendCustomEntry(name, data)
            appended(session.sessionManager.getEntry(id))
        }
        runtime.appendUsage = { data: dynamic ->
            guard()
            appended(session.sessionManager.appendUsage(data.kind, data.provider, data.model, data.usage, data.note))
        }
        runtime.setLabel = { id: String, name: dynamic -> session.sessionManager.appendLabelChange(id, name) }
        runtime.sendMessage = { message: dynamic, options: dynamic -> session.sendCustomMessage(message, options) }
        runtime.sendUserMessage = { content: dynamic, options: dynamic ->
            session.sendUserMessage(content, options).catch { failure ->
                if (runtime.reportError != null) runtime.reportError(json(
                    "event" to "sendUserMessage", "error" to failure.message
                )) else session.reportExtensionError(failure.message)
                "handled"
            }
        }
    }

    private fun appended(entry: dynamic) {
        if (entry != null) startPromise { session.emit(json("type" to "entry_appended", "entry" to entry)) }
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
            if (result.block == true || result.cancel == true || result.action == "handled") break
            if (event.type == "input" && result.action == "transform") {
                if (result.text != null) event.text = result.text
                if (result.images != null) event.images = result.images
            }
        }
        return merged
    }

    private fun emit(event: dynamic) = startPromise { fire(event) }

    private fun boundary(base: dynamic, preview: dynamic) = startPromise {
        var entries: dynamic = js("[]")
        var next = false
        var snapshot = preview(entries)
        var verified = true
        val type = base.type as String
        for (handler in handlers(type)) {
            val event = js("Object").assign(json(), base, json(
                "entries" to entries, "continue" to next, "context" to snapshot
            ))
            try {
                val result = resolve(handler(event, context))
                if (result?.entries != null) entries = result.entries
                if (result != null && result["continue"] != null) next = result["continue"] == true
            } catch (failure: dynamic) {
                for (listener in errors.toList()) listener(json("event" to type, "error" to failure.message))
            }
            try {
                snapshot = preview(entries)
                verified = true
            } catch (failure: dynamic) {
                verified = false
                for (listener in errors.toList()) listener(json(
                    "event" to type, "error" to "Invalid boundary entries: ${failure.message}"
                ))
            }
        }
        json("entries" to (if (verified) entries else js("[]")), "continue" to (next && verified))
    }

    private fun command(name: String): dynamic {
        for (extension in extensions) {
            val value = extension.commands?.get(name)
            if (value != null) return value
        }
        return undefined
    }

    private fun messageEnd(event: dynamic) = startPromise {
        var replacement: dynamic = undefined
        for (handler in handlers("message_end")) {
            val result = resolve(handler(event, context))
            if (result?.message != null) {
                replacement = result.message
                event.message = replacement
            }
        }
        replacement
    }

    private fun emitContext(messages: dynamic) = startPromise {
        var current: Array<dynamic> = js("structuredClone")(messages)
        for (handler in handlers("context")) {
            val visible = current.filter { it.role != "system" }
            val event = json("type" to "context", "messages" to visible.toTypedArray()).asDynamic()
            val returned: Array<dynamic> = resolve(handler(event, context))?.messages ?: event.messages
            if (returned.size == visible.size && returned.indices.all { returned[it] === visible[it] }) continue
            val values = session.agent.values
            val head = Transcript.currentSystem(values.messages(current))
            current = if (head == null) returned else values.exports(listOf(head)).concat(returned)
        }
        for (handler in handlers("context_with_system")) {
            val hadHead = current.firstOrNull()?.role == "system"
            val event = json("type" to "context_with_system", "messages" to current)
            current = resolve(handler(event, context))?.messages ?: current
            if (hadHead && current.firstOrNull()?.role != "system") {
                val error = json("event" to "context_with_system", "error" to
                    "Handler removed the leading system message; preserve it to retain the prompt and initial tools.")
                for (subscriber in errors.toList()) subscriber(error)
            }
        }
        current
    }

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
            event.systemPrompt = session.renderPrompt(event.systemPromptOptions)
            val result = resolve(handler(event, context))
            if (result?.message != null) additions.push(result.message)
            if (result?.systemPromptOptions != null) event.systemPromptOptions = result.systemPromptOptions
            if (result?.systemPrompt != null) event.systemPromptOptions.forceSystemPrompt = result.systemPrompt
        }
        json("messages" to additions, "systemPromptOptions" to event.systemPromptOptions)
    }

    fun runner(): dynamic = json(
        "onError" to { handler: dynamic ->
            errors.add(handler)
            val unsubscribe: () -> Unit = { errors.remove(handler) }
            unsubscribe
        },
        "emitError" to { event: dynamic -> for (handler in errors.toList()) handler(event) },
        "hasHandlers" to { name: String -> handlers(name).isNotEmpty() },
        "emit" to ::emit, "emitMessageEnd" to ::messageEnd, "emitToolCall" to ::emit,
        "emitBoundary" to ::boundary,
        "getActiveTools" to { check(valid) { "Extension runner is stale" }; session.getActiveToolNames() },
        "setCommandActions" to { actions: dynamic -> guardedContext(actions, ::guard, context) },
        "getCommand" to ::command, "createContext" to { context },
        "emitInput" to ::input, "emitBeforeAgentStart" to ::beforeAgentStart, "emitContext" to ::emitContext,
        "invalidate" to { valid = false; if (runtime.invalidate != null) runtime.invalidate() },
        "detach" to { valid = false }
    )
}

internal fun sessionContext(session: JsAgentSession, guard: () -> Unit): dynamic = guardedContext(json(
    "cwd" to session.cwd,
    "sessionManager" to sessionView(session.sessionManager, guard),
    "getSystemPrompt" to { session.systemPrompt },
    "getSystemPromptOptions" to { session.getSystemPromptOptions() },
    "isIdle" to { session.isIdle },
    "hasPendingMessages" to { session.pendingMessageCount > 0 },
    "getContextUsage" to { session.getContextUsage() },
    "abort" to { session.abort(); Unit },
    "waitForIdle" to { session.waitForIdle() },
    "reload" to { session.reload() },
    "navigateTree" to { id: String, options: dynamic -> session.navigateTree(id, options) }
), guard)

// Check on both lookup and call: an extension may save a method before the session switches.
private fun guardedFunction(receiver: dynamic, method: dynamic, guard: () -> Unit): dynamic =
    js("(function () { guard(); return method.apply(receiver, arguments); })")

internal fun guardedContext(source: dynamic, guard: () -> Unit, target: dynamic = json()): dynamic {
    val keys: Array<String> = js("Object").keys(source)
    for (key in keys) {
        val read = {
            guard()
            val value = source[key]
            if (jsTypeOf(value) == "function") guardedFunction(source, value, guard) else value
        }
        js("Object").defineProperty(target, key, json("get" to read, "enumerable" to true, "configurable" to true))
    }
    return target
}

internal fun sessionView(manager: JsSessionManager, guard: () -> Unit): dynamic {
    val view = json()
    for (name in listOf("getCwd", "getSessionDir", "getSessionId", "getSessionFile", "getLeafId",
        "getLeafEntry", "getEntry", "getLabel", "getBranch", "buildContextEntries", "buildSessionProjection",
        "getHeader", "getEntries", "getTree", "getSessionName")) {
        view[name] = guardedFunction(manager, manager.asDynamic()[name], guard)
    }
    return view
}
