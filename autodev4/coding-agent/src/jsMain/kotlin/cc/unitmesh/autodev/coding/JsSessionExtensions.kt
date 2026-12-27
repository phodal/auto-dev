package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import cc.unitmesh.autodev.coding.tools.Exposure
import cc.unitmesh.autodev.coding.tools.ToolAccess
import cc.unitmesh.autodev.coding.tools.ToolSelectionPlan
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
    private val dispatch = JsExtensionDispatch(extensions, context, ::guard, ::reportError)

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

    private fun userBash(event: dynamic) = startPromise {
        guard()
        requireUserBashEvent(event)
        resolve(dispatch.userBash(event))
    }

    private fun command(name: String): dynamic = commands.getCommand(name)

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
        "hasHandlers" to { name: String -> dispatch.hasHandlers(name) },
        "emit" to dispatch::emitCompat, "emitMessageEnd" to dispatch::messageEnd, "emitToolCall" to dispatch::emitToolCall,
        "emitUserBash" to ::userBash, "emitToolResult" to dispatch::emitToolResult, "emitBoundary" to dispatch::boundary,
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
        "emitInput" to dispatch::input,
        "emitBeforeAgentStart" to { trigger: dynamic, system: dynamic ->
            dispatch.beforeAgentStart(trigger, system, session::renderPrompt)
        },
        "emitContext" to dispatch::emitContext,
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
