package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import cc.unitmesh.autodev.ai.Transcript
import cc.unitmesh.autodev.coding.tools.Exposure
import cc.unitmesh.autodev.coding.tools.ToolAccess
import cc.unitmesh.autodev.coding.tools.ToolSelectionPlan
import kotlin.js.Promise
import kotlin.js.json

/** The trusted host supplies definitions. Keep selection independent of the executable JS objects. */
@OptIn(ExperimentalJsExport::class)
@JsExport
class JsTrustedToolSelection(options: dynamic) {
    private val settings = options.settingsManager
    private fun defaults() = if (settings?.getDefaultTools == null) null else toolNames(settings.getDefaultTools())
    private var previousDefaults = defaults()
    private var previousActive = emptyList<String>()
    private val baseOverride = options.baseToolsOverride
    private val initial = toolNames(options.initialActiveToolNames) ?: toolNames(options.defaultToolNames)
        ?: if (baseOverride != null && options.noTools == null && options.allowedToolNames == null && options.tools == null)
            toolNames(js("Object").keys(baseOverride)) else null
    private val plan = ToolSelectionPlan(
        toolNames(options.tools), options.noTools as? String, toolNames(options.allowedToolNames),
        toolNames(options.excludeTools).orEmpty() + toolNames(options.excludedToolNames).orEmpty(),
        initial, options.usesDefaultTools as? Boolean, toolNames(options.defaultToolModifiers).orEmpty()
    )
    val config: dynamic = json(
        "allowedToolNames" to plan.allowed?.toTypedArray(),
        "excludedToolNames" to plan.excluded.toTypedArray(),
        "initialActiveToolNames" to plan.startup(previousDefaults).toTypedArray()
    )
    private lateinit var session: JsAgentSession
    private lateinit var install: (Array<String>) -> Unit
    private var baseNames = emptySet<String>()

    private fun catalog() = session.getAllTools().map {
        ToolAccess(it.name, Exposure.parse(it.exposure as? String), it.defaultActive != false)
    }

    private fun active() = session.getActiveToolNames().toList()
    private fun apply(tools: List<ToolAccess>, names: List<String>) {
        val current = active()
        val selected = plan.select(tools, current, names)
        if (selected != current) install(selected.toTypedArray())
    }

    fun bind(session: JsAgentSession, base: Array<dynamic>, install: (Array<String>) -> Unit) {
        this.session = session
        this.install = install
        baseNames = base.map { it.name as String }.toSet()
        val tools = catalog()
        val restored = plan.restore(session.sessionManager.current().getBranch(), tools.filter { it.name !in baseNames })
        apply(tools, restored ?: plan.refresh(active(), tools, emptyList()))
    }

    fun select(names: Array<String>): Array<String> = plan.select(catalog(), active(), names.toList()).toTypedArray()

    internal fun refresh() {
        val previous = catalog().filter { it.activateOnRegistration }.map { it.name }.toSet()
        session.refreshTools()
        val tools = catalog()
        val added = tools.filter { it.activateOnRegistration && it.name !in previous }.map { it.name }
        apply(tools, plan.refresh(active(), tools, added))
    }

    // Selection must be final before extension handlers observe a new branch or reloaded settings.
    fun beforeEvent(event: dynamic) {
        when (event.type) {
            "session_shutdown" -> if (event.reason == "reload") {
                previousDefaults = defaults()
                previousActive = active()
            }
            "session_start" -> if (event.reason == "reload") {
                val tools = catalog()
                val additions = tools.filter { it.name !in baseNames && it.activateOnRegistration }.map { it.name }
                apply(tools, plan.refresh(plan.reload(previousActive, previousDefaults, defaults()), tools, additions))
            }
            "session_tree" -> {
                val tools = catalog()
                plan.restore(
                    session.sessionManager.current().getBranch(), tools.filter { it.name !in baseNames }, navigating = true
                )?.let { apply(tools, it) }
            }
        }
    }
}

/** Bind already-loaded host callbacks. Never evaluate plugin source in the shared runtime. */
internal class JsSessionExtensions(
    private val session: JsAgentSession, loaded: dynamic, local: JsModelRuntime? = null
) {
    private val extensions = loaded.extensions.unsafeCast<Array<dynamic>>()
    private val runtime: dynamic = loaded.runtime
    private val errors = mutableSetOf<dynamic>()
    private var deliveredErrors = 0
    private var valid = true

    // Event-bus handlers can finish after their session has been replaced.
    private fun reportError(event: dynamic) {
        if (valid) for (listener in errors.toList()) listener(event)
    }

    private fun invalidate() {
        if (!valid) return
        valid = false
        errors.clear()
        if (session.extensionModels === models.local) session.extensionModels = null
        // Host registrations stay until the loader retires this generation.
        if (models.local != null) models.clear()
        if (runtime.invalidate != null) runtime.invalidate()
    }

    private fun guard() {
        if (valid) return
        if (runtime?.assertActive != null) runtime.assertActive()
        error("Extension runner is stale")
    }

    private val models = JsSessionModelRegistry(session.modelRuntime, ::guard, session.extensionTransport, local)
    private val commands = JsExtensionCommands(extensions, ::guard)
    private val context = guardedContext(json("modelRegistry" to models.view), ::guard, sessionContext(session, ::guard))

    private fun send(event: String, action: () -> dynamic) {
        guard()
        startPromise {
            try {
                resolve(action())
            } catch (failure: dynamic) {
                reportError(json("extensionPath" to "<runtime>", "event" to event, "error" to extensionErrorMessage(failure)))
            }
        }
    }

    init {
        runtime.reportError = ::reportError
        runtime.createContext = { guard(); context }
        runtime.getActiveTools = { guard(); session.getActiveToolNames() }
        runtime.getThinkingLevel = { guard(); session.thinkingLevel }
        runtime.setThinkingLevel = { level: String -> guard(); session.setThinkingLevel(level) }
        runtime.setModel = { model: dynamic ->
            guard()
            startPromise {
                try {
                    resolve(session.setModel(model))
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }
        runtime.getAllTools = { guard(); session.getAllTools() }
        runtime.getSettings = { guard(); session.settingsManager?.getSettings() ?: json() }
        runtime.setActiveTools = { names: Array<String> -> guard(); session.setActiveToolsByName(names) }
        runtime.refreshTools = {
            guard()
            val selection = session.asDynamic().toolSelection as? JsTrustedToolSelection
            if (selection == null) session.refreshTools() else selection.refresh()
        }
        runtime.getSessionName = { guard(); session.sessionManager.getSessionName() }
        runtime.setSessionName = { name: String -> guard(); session.setSessionName(name) }
        runtime.appendEntry = { name: String, data: dynamic ->
            guard()
            val id = session.sessionManager.appendCustomEntry(name, data)
            appended(session.sessionManager.getEntry(id))
        }
        runtime.appendUsage = { data: dynamic ->
            guard()
            appended(session.sessionManager.appendUsage(data.kind, data.provider, data.model, data.usage, data.note))
        }
        runtime.setLabel = { id: String, name: dynamic ->
            guard()
            session.sessionManager.appendLabelChange(id, name)
        }
        runtime.sendMessage = { message: dynamic, options: dynamic ->
            send("send_message") { session.sendCustomMessage(message, options) }
        }
        runtime.sendUserMessage = { content: dynamic, options: dynamic ->
            send("send_user_message") { session.sendUserMessage(content, options) }
        }
    }

    fun bindProviders() {
        session.extensionModels = models.local
        val registry = models.runtime
        bindRegistrationGeneration(registry, runtime)
        if (registry.registerProvider != null) runtime.registerProvider = { first: dynamic, second: dynamic ->
            guard()
            leasedRegisterProvider(registry, runtime, first, second)
            session.refreshRegisteredModel()
        }
        if (registry.registerNativeProvider != null) runtime.registerNativeProvider = { provider: dynamic ->
            guard()
            leasedRegisterNativeProvider(registry, runtime, provider)
            session.refreshRegisteredModel()
        }
        if (registry.registerVirtualModel != null) runtime.registerVirtualModel = { definition: dynamic ->
            guard()
            leasedRegisterVirtualModel(registry, runtime, definition)
            session.refreshRegisteredModel()
        }
        if (registry.unregisterProvider != null) runtime.unregisterProvider = { name: String ->
            guard()
            leasedUnregisterProvider(registry, runtime, name)
            session.refreshRegisteredModel()
        }
        if (registry.unregisterVirtualModel != null) runtime.unregisterVirtualModel = { provider: String, id: String ->
            guard()
            leasedUnregisterVirtualModel(registry, runtime, provider, id)
            session.refreshRegisteredModel()
        }
        val pending = listOf("pendingProviderRegistrations", "pendingNativeProviderRegistrations",
            "pendingVirtualModelRegistrations").any { (runtime[it]?.length as? Int ?: 0) > 0 }
        val failures = jsApplyProviderRegistrations(registry, runtime)
        if (pending) session.refreshRegisteredModel()
        for (error in failures) {
            session.registrationErrors.add(error)
            if (errors.isNotEmpty()) {
                deliveredErrors = session.registrationErrors.size
                reportError(error)
            }
        }
    }

    private fun appended(entry: dynamic) {
        if (entry != null) startPromise { session.emit(json("type" to "entry_appended", "entry" to entry)) }
    }

    private class Handler(val path: dynamic, val type: String, val callback: dynamic)

    private fun handlers(type: String): List<Handler> = extensions.flatMap { extension ->
        val functions = extension.handlers.get(type)
        if (functions == null) emptyList() else functions.unsafeCast<Array<dynamic>>().map { Handler(extension.path, type, it) }
    }

    private fun reportFailure(handler: Handler, failure: dynamic, prefix: String = "") {
        reportError(json(
            "extensionPath" to handler.path, "event" to handler.type, "error" to (prefix + extensionErrorMessage(failure)),
            "stack" to if (failure is Throwable) failure.stack else undefined
        ))
    }

    private suspend fun invoke(handler: Handler, event: dynamic): dynamic {
        val callback = handler.callback
        val pending = try {
            Promise.resolve<dynamic>(callback(event, context))
        } catch (failure: dynamic) {
            Promise.reject(failure)
        }
        // A rejected tool preflight must prevent execution. Other handlers report the original
        // JS failure before the coroutine bridge normalizes it to a Kotlin exception.
        if (handler.type == "tool_call") return resolve(pending)
        return resolve(pending.catch<dynamic> { failure: dynamic ->
            reportFailure(handler, failure)
            // Fail closed so callers cannot fall back to local execution.
            if (handler.type == "user_bash") throw failure
            undefined
        })
    }

    private fun userBash(event: dynamic) = startPromise {
        guard()
        requireUserBashEvent(event)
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

    private suspend fun fire(event: dynamic): dynamic {
        var merged: dynamic = undefined
        for (handler in handlers(event.type)) {
            val result = invoke(handler, event) ?: continue
            merged = result
            if (event.type == "before_provider_request") event.payload = result
            if (result.block == true || result.cancel == true || result.action == "handled") break
        }
        return merged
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

    private fun emit(event: dynamic) = startPromise {
        if (event.type == "tool_result") toolResult(event) else fire(event)
    }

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
            val result = invoke(handler, event)
            if (result?.entries != null) entries = result.entries
            if (result != null && result["continue"] != null) next = result["continue"] == true
            try {
                snapshot = preview(entries)
                verified = true
            } catch (failure: dynamic) {
                verified = false
                reportFailure(handler, failure, "Invalid boundary entries: ")
            }
        }
        json("entries" to (if (verified) entries else js("[]")), "continue" to (next && verified))
    }

    private fun command(name: String): dynamic = commands.getCommand(name)

    private fun messageEnd(event: dynamic) = startPromise {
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

    private fun emitContext(messages: dynamic) = startPromise {
        var current: Array<dynamic> = js("structuredClone")(messages)
        for (handler in handlers("context")) {
            val visible = current.filter { it.role != "system" }
            val event = json("type" to "context", "messages" to visible.toTypedArray()).asDynamic()
            val returned: Array<dynamic> = invoke(handler, event)?.messages ?: event.messages
            if (returned.size == visible.size && returned.indices.all { returned[it] === visible[it] }) continue
            val values = session.agent.values
            val head = Transcript.currentSystem(values.messages(current))
            current = if (head == null) returned else values.exports(listOf(head)).concat(returned)
        }
        for (handler in handlers("context_with_system")) {
            val hadHead = current.firstOrNull()?.role == "system"
            val event = json("type" to "context_with_system", "messages" to current)
            current = invoke(handler, event)?.messages ?: current
            if (hadHead && current.firstOrNull()?.role != "system") {
                reportError(json("extensionPath" to handler.path, "event" to "context_with_system", "error" to
                    "Handler removed the leading system message; preserve it to retain the prompt and initial tools."))
            }
        }
        current
    }

    private fun input(text: String, images: dynamic, source: String, delivery: dynamic) = startPromise {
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

    private fun beforeAgentStart(trigger: dynamic, system: dynamic) = startPromise {
        val additions = js("[]")
        val event = js("Object").assign(json("type" to "before_agent_start", "systemPromptOptions" to system), trigger)
        for (handler in handlers("before_agent_start")) {
            event.systemPrompt = session.renderPrompt(event.systemPromptOptions)
            val result = invoke(handler, event)
            if (result?.message != null) additions.push(result.message)
            if (result?.systemPromptOptions != null) event.systemPromptOptions = result.systemPromptOptions
            if (result?.systemPrompt != null) event.systemPromptOptions.forceSystemPrompt = result.systemPrompt
        }
        json("messages" to additions, "systemPromptOptions" to event.systemPromptOptions)
    }

    fun runner(): dynamic = json(
        "onError" to { handler: dynamic ->
            guard()
            // The constructor drains provider registrations before hosts can bind onError.
            while (deliveredErrors < session.registrationErrors.size) {
                handler(snapshotValue(session.registrationErrors[deliveredErrors++]))
            }
            errors.add(handler)
            val unsubscribe: () -> Unit = { errors.remove(handler) }
            unsubscribe
        },
        "emitError" to ::reportError,
        "hasHandlers" to { name: String -> handlers(name).isNotEmpty() },
        "emit" to ::emit, "emitMessageEnd" to ::messageEnd, "emitToolCall" to ::emit,
        "emitUserBash" to ::userBash, "emitToolResult" to ::emit, "emitBoundary" to ::boundary,
        "getActiveTools" to { check(valid) { "Extension runner is stale" }; session.getActiveToolNames() },
        "setCommandActions" to { actions: dynamic -> guardedContext(actions, ::guard, context) },
        "setUIContext" to { ui: dynamic, mode: dynamic ->
            guardedContext(json("ui" to ui, "hasUI" to (ui != null), "mode" to (mode ?: "print")), ::guard, context)
        },
        "getCommand" to ::command, "getRegisteredCommands" to { commands.getRegisteredCommands() },
        "getCommandDiagnostics" to { commands.getCommandDiagnostics() },
        "createContext" to { context }, "createCommandContext" to { context },
        "createToolContext" to { id: String, signal: dynamic ->
            guard()
            session.calls.createToolContext(context, id, signal, ::guard)
        },
        "emitInput" to ::input, "emitBeforeAgentStart" to ::beforeAgentStart, "emitContext" to ::emitContext,
        "invalidate" to ::invalidate
    )
}

internal fun extensionErrorMessage(failure: dynamic) =
    if (failure is Throwable) failure.message else js("String")(failure) as String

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
), guard, js("Object").defineProperties(json(), json(
    "model" to json("get" to { guard(); publicModel(session.model) }, "enumerable" to true),
    "thinkingLevel" to json("get" to { guard(); session.thinkingLevel }, "enumerable" to true),
    "scopedModels" to json("get" to {
        guard()
        session.scopedModels.map { entry ->
            json("model" to publicModel(entry.model), "thinkingLevel" to (entry.thinkingLevel ?: undefined))
        }.toTypedArray()
    }, "enumerable" to true)
)))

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
