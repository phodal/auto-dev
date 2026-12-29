package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import cc.unitmesh.autodev.ai.getCurrentSystemMessage
import cc.unitmesh.autodev.coding.prompt.jsBuildSystemPrompt
import kotlin.js.Promise
import kotlin.js.json

/** Shared event dispatch for a session runner and a standalone ExtensionRunner. */
internal class JsExtensionDispatch(
    val extensions: Array<dynamic>,
    val context: dynamic,
    val guard: () -> Unit,
    val reportError: (dynamic) -> Unit,
) {
    private class Handler(val path: dynamic, val type: String, val callback: dynamic)

    fun hasHandlers(type: String): Boolean = handlers(type).isNotEmpty()

    private fun handlers(type: String): List<Handler> = extensions.flatMap { extension ->
        val functions = extension.handlers.get(type)
        if (functions == null) emptyList()
        else js("Array").from(functions).unsafeCast<Array<dynamic>>().map { Handler(extension.path, type, it) }
    }

    private fun reportFailure(handler: Handler, failure: dynamic, prefix: String = "") {
        reportError(json(
            "extensionPath" to handler.path, "event" to handler.type, "error" to (prefix + extensionErrorMessage(failure)),
            "stack" to if (failure is Throwable) failure.stack else undefined
        ))
    }

    private suspend fun invoke(handler: Handler, event: dynamic, ctx: dynamic = context): dynamic {
        val callback = handler.callback
        val pending = try {
            Promise.resolve<dynamic>(callback(event, ctx))
        } catch (failure: dynamic) {
            Promise.reject(failure)
        }
        // A rejected tool preflight must prevent execution. Other handlers report the original
        // JS failure before the coroutine bridge normalizes it to a Kotlin exception.
        val result = if (handler.type == "tool_call") resolve(pending)
        else resolve(pending.catch<dynamic> { failure: dynamic ->
            // Dispose or reload during this handler must not be reported and skipped.
            guard()
            reportFailure(handler, failure)
            // Fail closed so callers cannot fall back to local execution.
            if (handler.type == "user_bash") throw failure
            undefined
        })
        // Recheck after await so a dispose in this handler stops later callbacks.
        guard()
        return result
    }

    private fun isSessionBefore(type: dynamic) =
        type == "session_before_switch" || type == "session_before_fork" ||
            type == "session_before_compact" || type == "session_before_tree"

    private fun truthy(value: dynamic) = js("Boolean")(value) as Boolean

    /** Session emit keeps tool_result routing and provider payload chaining on the generic path. */
    fun emitCompat(event: dynamic) = startPromise {
        guard()
        if (event.type == "tool_result") toolResult(event) else fire(event)
    }

    fun emit(event: dynamic) = startPromise {
        guard()
        var result: dynamic = undefined
        val before = isSessionBefore(event.type)
        for (handler in handlers(event.type as String)) {
            val handlerResult = invoke(handler, event)
            if (!before || !truthy(handlerResult)) continue
            result = handlerResult
            if (result.cancel == true) return@startPromise result
        }
        result
    }

    private suspend fun fire(event: dynamic): dynamic {
        var merged: dynamic = undefined
        for (handler in handlers(event.type as String)) {
            val result = invoke(handler, event) ?: continue
            merged = result
            if (event.type == "before_provider_request") event.payload = result
            if (result.block == true || result.cancel == true || result.action == "handled") break
        }
        return merged
    }

    fun userBash(event: dynamic) = startPromise {
        guard()
        for (handler in handlers("user_bash")) {
            val result = invoke(handler, event)
            if (isUnhandledUserBash(result)) continue
            if (!isUserBashEventResult(result)) {
                val failure = Exception(INVALID_USER_BASH_RESULT)
                reportFailure(handler, failure)
                throw failure
            }
            return@startPromise result
        }
        undefined
    }

    // Each handler sees the preceding handler's edits. Keep the original event and call identity intact.
    private suspend fun toolResult(event: dynamic): dynamic {
        val current = js("Object").assign(json(), event)
        val fields = listOf("content", "details", "structuredContent", "isError", "usage")
        var changed = false
        for (handler in handlers("tool_result")) {
            val patch = invoke(handler, current) ?: continue
            if (patch.content !== undefined && patch.structuredContent === undefined) {
                js("Reflect").deleteProperty(current, "structuredContent")
            }
            for (field in fields) {
                if (patch[field] === undefined) continue
                current[field] = patch[field]
                changed = true
            }
        }
        if (!changed) return undefined
        val result: dynamic = json()
        for (field in fields) result[field] = current[field]
        return result
    }

    fun emitToolCall(event: dynamic) = startPromise {
        guard()
        var result: dynamic = undefined
        for (handler in handlers("tool_call")) {
            val handlerResult = invoke(handler, event)
            if (!truthy(handlerResult)) continue
            result = handlerResult
            if (result.block == true) return@startPromise result
        }
        result
    }

    fun emitToolResult(event: dynamic) = startPromise {
        guard()
        toolResult(event)
    }

    fun messageEnd(event: dynamic) = startPromise {
        guard()
        var replacement: dynamic = undefined
        for (handler in handlers("message_end")) {
            val result = invoke(handler, event)
            if (result?.message != null) {
                if (result.message.role != event.message.role) {
                    reportError(json("extensionPath" to handler.path, "event" to "message_end",
                        "error" to "message_end handlers must return a message with the same role"))
                    continue
                }
                replacement = result.message
                event.message = replacement
            }
        }
        replacement
    }

    fun boundary(base: dynamic, preview: dynamic) = startPromise {
        guard()
        var entries: dynamic = js("[]")
        var next = false
        var snapshot = resolve(preview(entries))
        var verified = true
        val type = base.type as String
        for (handler in handlers(type)) {
            val event = js("Object").assign(json(), base, json(
                "entries" to entries, "continue" to next, "context" to snapshot
            ))
            val result = invoke(handler, event)
            if (result != null && result.entries !== undefined) entries = result.entries
            if (result != null && result["continue"] !== undefined) next = result["continue"] == true
            try {
                snapshot = resolve(preview(entries))
                verified = true
            } catch (failure: dynamic) {
                verified = false
                reportFailure(handler, failure, "Invalid boundary entries: ")
            }
        }
        if (verified) json("entries" to entries, "continue" to next, "context" to snapshot, "valid" to true)
        else json("entries" to js("[]"), "continue" to false, "context" to snapshot, "valid" to false)
    }

    private fun sameMessages(left: dynamic, right: dynamic): Boolean {
        val size = left.length as Int
        if (size != right.length as Int) return false
        return (0 until size).all { left[it] === right[it] }
    }

    private fun restoreSystemMessages(current: dynamic, visible: dynamic, returned: dynamic): dynamic {
        if (sameMessages(returned, visible)) return current
        val head = getCurrentSystemMessage(current)
        return if (head == null || head === undefined) returned else arrayOf(head).asDynamic().concat(returned)
    }

    fun emitContext(messages: dynamic) = startPromise {
        guard()
        var current: dynamic = js("structuredClone")(messages)
        for (handler in handlers("context")) {
            val visible = js("Array").from(current).unsafeCast<Array<dynamic>>()
                .filter { it.role != "system" }.toTypedArray()
            val snapshot = visible.copyOf()
            val event = json("type" to "context", "messages" to visible).asDynamic()
            val result = invoke(handler, event)
            val returned = result?.messages ?: if (sameMessages(visible, snapshot)) undefined else visible
            if (returned === undefined) continue
            current = restoreSystemMessages(current, snapshot, returned)
        }
        for (handler in handlers("context_with_system")) {
            val hadHead = current.length as Int > 0 && current[0]?.role == "system"
            val event = json("type" to "context_with_system", "messages" to current)
            current = invoke(handler, event)?.messages ?: current
            if (hadHead && (current.length as Int == 0 || current[0]?.role != "system")) {
                reportError(json("extensionPath" to handler.path, "event" to "context_with_system", "error" to
                    "Handler removed the leading system message; the request has no prompt or initial tool declarations. Keep it at index 0 or replace a dropped prefix with getCurrentSystemMessage()."))
            }
        }
        current
    }

    fun input(text: String, images: dynamic, source: String, delivery: dynamic) = startPromise {
        guard()
        var currentText: dynamic = text
        var currentImages: dynamic = images
        // Snapshot so a handler cannot observe later registrations on this emit.
        for (handler in handlers("input")) {
            val result = invoke(handler, inputEvent(currentText, currentImages, source, delivery))
            if (result?.action == "handled") return@startPromise result
            if (result?.action == "transform") {
                currentText = result.text
                currentImages = nextInputImages(currentImages, result)
            }
        }
        inputResult(text, images, currentText, currentImages)
    }

    fun emitBeforeProviderHeaders(headers: dynamic) = startPromise {
        guard()
        val event = json("type" to "before_provider_headers", "headers" to headers)
        for (handler in handlers("before_provider_headers")) invoke(handler, event)
        headers
    }

    fun emitBeforeProviderRequest(payload: dynamic) = startPromise {
        guard()
        var current = payload
        for (handler in handlers("before_provider_request")) {
            val result = invoke(handler, json("type" to "before_provider_request", "payload" to current))
            if (result !== undefined) current = result
        }
        current
    }

    private fun cloneList(value: dynamic): dynamic =
        if (value == null || value === undefined) js("[]") else js("Array").from(value)

    private fun cloneMap(value: dynamic): dynamic =
        js("Object").assign(js("{}"), if (value == null || value === undefined) js("{}") else value)

    private fun normalizePromptOptions(input: dynamic): dynamic {
        val source = input ?: json()
        val guidelines = js("{}")
        val raw = source.toolGuidelines
        if (raw != null && raw !== undefined) {
            for (key in js("Object").keys(raw).unsafeCast<Array<String>>()) {
                guidelines[key] = cloneList(raw[key])
            }
        }
        val files = cloneList(source.contextFiles)
        for (index in 0 until (files.length as Int)) files[index] = cloneMap(files[index])
        val skills = cloneList(source.skills)
        for (index in 0 until (skills.length as Int)) skills[index] = cloneMap(skills[index])
        val tools = source.selectedTools
        return json(
            "customPrompt" to source.customPrompt,
            "forceSystemPrompt" to source.forceSystemPrompt,
            "selectedTools" to if (tools == null || tools === undefined)
                arrayOf("read", "bash", "edit", "write") else cloneList(tools),
            "hiddenTools" to cloneList(source.hiddenTools),
            "toolSnippets" to cloneMap(source.toolSnippets),
            "toolGuidelines" to guidelines,
            "promptGuidelines" to cloneList(source.promptGuidelines),
            "appendSystemPrompt" to (source.appendSystemPrompt ?: ""),
            "sections" to cloneMap(source.sections),
            "model" to if (source.model == null || source.model === undefined) undefined else cloneMap(source.model),
            "cwd" to source.cwd,
            "contextFiles" to files,
            "skills" to skills,
        )
    }

    private fun promptContext(render: () -> String): dynamic {
        val copy = js("Object").defineProperties(js("{}"), js("Object").getOwnPropertyDescriptors(context))
        js("Object").defineProperty(copy, "getSystemPrompt", json(
            "configurable" to true, "enumerable" to true, "writable" to true,
            "value" to { guard(); render() }
        ))
        return copy
    }

    fun beforeAgentStart(trigger: dynamic, system: dynamic, render: ((dynamic) -> String)? = null) = startPromise {
        guard()
        val additions = js("[]")
        if (render != null) {
            val event = js("Object").assign(json("type" to "before_agent_start", "systemPromptOptions" to system), trigger)
            for (handler in handlers("before_agent_start")) {
                event.systemPrompt = render(event.systemPromptOptions)
                val result = invoke(handler, event)
                if (result?.message != null) additions.push(result.message)
                if (result?.systemPromptOptions != null) event.systemPromptOptions = result.systemPromptOptions
                if (result?.systemPrompt != null) event.systemPromptOptions.forceSystemPrompt = result.systemPrompt
            }
            return@startPromise json("messages" to additions, "systemPromptOptions" to event.systemPromptOptions)
        }
        val options = normalizePromptOptions(system)
        val renderPrompt = { jsBuildSystemPrompt(options) }
        val ctx = promptContext(renderPrompt)
        val event = js("Object").assign(json(), trigger)
        event.type = "before_agent_start"
        event.systemPromptOptions = options
        js("Object").defineProperty(event, "systemPrompt", json(
            "enumerable" to true, "configurable" to true, "get" to renderPrompt
        ))
        for (handler in handlers("before_agent_start")) {
            val result = invoke(handler, event, ctx)
            if (result?.message != null) additions.push(result.message)
            if (result != null && result.systemPrompt !== undefined) options.forceSystemPrompt = result.systemPrompt
        }
        json("messages" to additions, "systemPromptOptions" to options)
    }

    private fun cacheWarming(event: dynamic) = startPromise {
        guard()
        var decision = event.action
        for (handler in handlers(event.type)) {
            guard()
            val response = invoke(handler, event)
            if (response?.action !== undefined) decision = response.action
        }
        decision
    }

    fun api(): dynamic = json(
        "hasHandlers" to { name: String -> hasHandlers(name) },
        "emit" to { event: dynamic -> emit(event) },
        "emitContext" to { messages: dynamic -> emitContext(messages) },
        "emitUserBash" to { event: dynamic -> userBash(event) },
        "emitInput" to { text: String, images: dynamic, source: String, delivery: dynamic ->
            input(text, images, source, delivery)
        },
        "emitToolCall" to { event: dynamic -> emitToolCall(event) },
        "emitMessageEnd" to { event: dynamic -> messageEnd(event) },
        "emitCacheWarmingDecision" to { event: dynamic -> cacheWarming(event) },
        "emitToolResult" to { event: dynamic -> emitToolResult(event) },
        "emitBoundary" to { base: dynamic, preview: dynamic -> boundary(base, preview) },
        "emitBeforeAgentStart" to { trigger: dynamic, system: dynamic -> beforeAgentStart(trigger, system) },
        "emitBeforeProviderHeaders" to { headers: dynamic -> emitBeforeProviderHeaders(headers) },
        "emitBeforeProviderRequest" to { payload: dynamic -> emitBeforeProviderRequest(payload) },
    )
}
