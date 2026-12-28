package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.coding.session.JsSessionManager
import kotlin.js.Promise
import kotlin.js.json

private const val STALE =
    "This extension ctx is stale after session replacement or reload. Do not use a captured pi or command ctx " +
        "after ctx.newSession(), ctx.fork(), ctx.switchSession(), or ctx.reload(). For newSession, fork, and " +
        "switchSession, move post-replacement work into withSession and use the ctx passed to withSession. " +
        "For reload, do not use the old ctx after await ctx.reload()."

private val ACTION_NAMES = listOf(
    "sendMessage", "sendUserMessage", "appendEntry", "appendUsage", "setSessionName", "getSessionName",
    "setLabel", "getActiveTools", "getAllTools", "getSettings", "setActiveTools", "refreshTools",
    "getCommands", "setModel", "getThinkingLevel", "setThinkingLevel",
)

private val SESSION_READS = listOf(
    "getCwd", "getSessionDir", "getSessionId", "getSessionFile", "getLeafId",
    "getLeafEntry", "getEntry", "getLabel", "getBranch", "buildContextEntries", "buildSessionProjection",
    "getHeader", "getEntries", "getTree", "getSessionName",
)

private fun missing(value: dynamic): Boolean = value == null || jsTypeOf(value) == "undefined"

private fun fn(value: dynamic): Boolean = jsTypeOf(value) == "function"

private fun resolved(value: dynamic): Promise<dynamic> = Promise.resolve(value)

/**
 * Trusted-host context and action binding for an independent ExtensionRunner.
 * Getters always read the latest bind. Captured methods fail after release.
 */
internal class JsRunnerContext(
    val runtime: dynamic,
    val cwd: String,
    val sessionManager: dynamic,
    val modelRegistry: dynamic,
    val guard: () -> Unit,
) {
    private var released = false
    private var coreBound = false
    val uiHost = JsRunnerUi(::active)
    private var mode: String = "print"
    private var providerActions: dynamic = undefined

    private var getModel: () -> dynamic = { undefined }
    private var getScopedModels: () -> dynamic = { js("[]") }
    private var isIdleFn: () -> dynamic = { true }
    private var isProjectTrustedFn: () -> dynamic = { true }
    private var getSignalFn: () -> dynamic = { undefined }
    private var abortFn: () -> Unit = {}
    private var hasPendingMessagesFn: () -> dynamic = { false }
    private var shutdownFn: () -> Unit = {}
    private var getContextUsageFn: () -> dynamic = { undefined }
    private var compactFn: (dynamic) -> Unit = {}
    private var getSystemPromptFn: () -> dynamic = { "" }
    private var getSystemPromptOptionsFn: () -> dynamic = { json("cwd" to cwd) }
    private var executeToolFn: dynamic = undefined
    private var getCallableToolsFn: () -> dynamic = { js("[]") }

    private var waitForIdleFn: () -> dynamic = { resolved(undefined) }
    private var newSessionFn: (dynamic) -> dynamic = { resolved(json("cancelled" to false)) }
    private var forkFn: (dynamic, dynamic) -> dynamic = { _, _ -> resolved(json("cancelled" to false)) }
    private var navigateTreeFn: (dynamic, dynamic) -> dynamic = { _, _ -> resolved(json("cancelled" to false)) }
    private var switchSessionFn: (dynamic, dynamic) -> dynamic = { _, _ -> resolved(json("cancelled" to false)) }
    private var reloadFn: () -> dynamic = { resolved(undefined) }

    private val models = JsSessionModelRegistry(modelRegistry, ::active)
    private val session = readonlySession()
    // Event dispatch can keep this object from construction; getters read later binds.
    private val live: dynamic = buildContext()

    private fun active() {
        guard()
        if (fn(runtime?.assertActive)) runtime.assertActive()
        if (released) error(STALE)
    }

    private fun readonlySession(): dynamic {
        val manager = sessionManager as? JsSessionManager
        if (manager != null) return sessionView(manager, ::active)
        val view: dynamic = json()
        val wrap = js(
            "(function (fn, manager, guard, snapshot) {" +
                "return function () { guard(); return snapshot(fn.apply(manager, arguments)); };" +
                "})",
        )
        for (name in SESSION_READS) {
            val method = if (sessionManager == null) null else sessionManager[name]
            if (!fn(method)) continue
            view[name] = wrap(method, sessionManager, ::active, ::snapshotValue)
        }
        return view
    }

    private fun scopedSnapshot(): dynamic {
        val source = getScopedModels() ?: return js("[]")
        // Preserve the live reference from a trusted host unless a model needs redaction.
        val entries = js("Array").from(source).unsafeCast<Array<dynamic>>()
        if (entries.none { entry ->
            val model = entry?.model
            model?.headers != null || model?.apiKey != null || model?.env != null || model?.authorization != null
        }) return source
        return entries.map { entry ->
            json(
                "model" to publicModel(entry?.model),
                "thinkingLevel" to (entry?.thinkingLevel ?: undefined),
            )
        }.toTypedArray()
    }

    private fun getter(target: dynamic, key: String, read: () -> dynamic) {
        js("Object").defineProperty(
            target, key, json("get" to read, "enumerable" to true, "configurable" to true),
        )
    }

    private fun put(target: dynamic, key: String, call: dynamic) {
        target[key] = call
    }

    private fun buildContext(): dynamic {
        val ctx: dynamic = json()
        getter(ctx, "ui") { active(); uiHost.current }
        getter(ctx, "mode") { active(); mode }
        getter(ctx, "hasUI") { active(); uiHost.bound }
        getter(ctx, "cwd") { active(); cwd }
        getter(ctx, "sessionManager") { active(); session }
        getter(ctx, "modelRegistry") { active(); models.view }
        getter(ctx, "model") { active(); publicModel(getModel()) }
        getter(ctx, "scopedModels") { active(); scopedSnapshot() }
        getter(ctx, "thinkingLevel") {
            active()
            if (!coreBound) "off" else runtime.getThinkingLevel()
        }
        getter(ctx, "signal") { active(); getSignalFn() }
        put(ctx, "isIdle", { active(); isIdleFn() })
        put(ctx, "isProjectTrusted", { active(); isProjectTrustedFn() })
        put(ctx, "abort", { active(); abortFn() })
        put(ctx, "hasPendingMessages", { active(); hasPendingMessagesFn() })
        put(ctx, "shutdown", { active(); shutdownFn() })
        put(ctx, "getContextUsage", { active(); getContextUsageFn() })
        put(ctx, "compact", { options: dynamic -> active(); compactFn(options) })
        put(ctx, "getSystemPrompt", { active(); getSystemPromptFn() })
        put(ctx, "getSystemPromptOptions", { active(); getSystemPromptOptionsFn() })
        return ctx
    }

    private fun bindCall(target: dynamic, name: String, source: dynamic) {
        val action = if (source == null) null else source[name]
        if (!fn(action)) return
        target[name] = { first: dynamic, second: dynamic ->
            active()
            action.call(source, first, second)
        }
    }

    private fun report(event: dynamic) {
        try {
            if (fn(runtime?.reportError)) runtime.reportError(event)
        } catch (_: dynamic) {
        }
    }

    private fun registerNow(kind: String, first: dynamic, second: dynamic) {
        val custom = providerActions
        when (kind) {
            "named" -> if (fn(custom?.registerProvider)) custom.registerProvider(first, second)
            else leasedRegisterProvider(models.runtime, runtime, first, second)
            "native" -> if (fn(custom?.registerNativeProvider)) custom.registerNativeProvider(first)
            else leasedRegisterNativeProvider(models.runtime, runtime, first)
            "virtual" -> if (fn(custom?.registerVirtualModel)) custom.registerVirtualModel(first)
            else leasedRegisterVirtualModel(models.runtime, runtime, first)
            "unregister" -> if (fn(custom?.unregisterProvider)) custom.unregisterProvider(first)
            else leasedUnregisterProvider(models.runtime, runtime, first as String)
            "unregisterVirtual" -> if (fn(custom?.unregisterVirtualModel)) custom.unregisterVirtualModel(first, second)
            else leasedUnregisterVirtualModel(models.runtime, runtime, first as String, second as String)
        }
    }

    fun bindCore(actions: dynamic, contextActions: dynamic, providerActions: dynamic = undefined) {
        active()
        this.providerActions = providerActions
        for (name in ACTION_NAMES) bindCall(runtime, name, actions)
        runtime.createContext = { active(); createContext() }

        if (fn(contextActions?.getModel)) getModel = { contextActions.getModel() }
        if (fn(contextActions?.getScopedModels)) getScopedModels = { contextActions.getScopedModels() }
        if (fn(contextActions?.isIdle)) isIdleFn = { contextActions.isIdle() }
        if (fn(contextActions?.isProjectTrusted)) isProjectTrustedFn = { contextActions.isProjectTrusted() }
        if (fn(contextActions?.getSignal)) getSignalFn = { contextActions.getSignal() }
        if (fn(contextActions?.abort)) abortFn = { contextActions.abort() }
        if (fn(contextActions?.hasPendingMessages)) hasPendingMessagesFn = { contextActions.hasPendingMessages() }
        if (fn(contextActions?.shutdown)) shutdownFn = { contextActions.shutdown() }
        if (fn(contextActions?.getContextUsage)) getContextUsageFn = { contextActions.getContextUsage() }
        if (fn(contextActions?.compact)) compactFn = { options -> contextActions.compact(options) }
        if (fn(contextActions?.getSystemPrompt)) getSystemPromptFn = { contextActions.getSystemPrompt() }
        getSystemPromptOptionsFn = if (fn(contextActions?.getSystemPromptOptions)) {
            { contextActions.getSystemPromptOptions() }
        } else {
            { json("cwd" to cwd) }
        }
        executeToolFn = contextActions?.executeTool
        if (fn(contextActions?.getCallableTools)) getCallableToolsFn = { contextActions.getCallableTools() }

        bindRegistrationGeneration(models.runtime, runtime)
        val failures = jsApplyProviderRegistrations(models.runtime, runtime)
        for (failure in failures) report(failure)

        runtime.registerProvider = { name: dynamic, config: dynamic, _: dynamic ->
            active(); registerNow("named", name, config)
        }
        runtime.registerNativeProvider = { provider: dynamic, _: dynamic ->
            active(); registerNow("native", provider, undefined)
        }
        runtime.unregisterProvider = { name: dynamic ->
            active(); registerNow("unregister", name, undefined)
        }
        runtime.registerVirtualModel = { definition: dynamic, _: dynamic ->
            active(); registerNow("virtual", definition, undefined)
        }
        runtime.unregisterVirtualModel = { provider: dynamic, id: dynamic ->
            active(); registerNow("unregisterVirtual", provider, id)
        }
        coreBound = true
    }

    fun bindCommandContext(actions: dynamic) {
        active()
        if (missing(actions)) {
            waitForIdleFn = { resolved(undefined) }
            newSessionFn = { resolved(json("cancelled" to false)) }
            forkFn = { _, _ -> resolved(json("cancelled" to false)) }
            navigateTreeFn = { _, _ -> resolved(json("cancelled" to false)) }
            switchSessionFn = { _, _ -> resolved(json("cancelled" to false)) }
            reloadFn = { resolved(undefined) }
            return
        }
        if (fn(actions.waitForIdle)) waitForIdleFn = { actions.waitForIdle() }
        if (fn(actions.newSession)) newSessionFn = { options -> actions.newSession(options) }
        if (fn(actions.fork)) forkFn = { entryId, options -> actions.fork(entryId, options) }
        if (fn(actions.navigateTree)) navigateTreeFn = { targetId, options -> actions.navigateTree(targetId, options) }
        if (fn(actions.switchSession)) switchSessionFn = { path, options -> actions.switchSession(path, options) }
        if (fn(actions.reload)) reloadFn = { actions.reload() }
    }

    fun createContext(): dynamic {
        active()
        return buildContext()
    }

    fun createCommandContext(): dynamic {
        active()
        val context = js("Object").defineProperties(json(), js("Object").getOwnPropertyDescriptors(createContext()))
        put(context, "getSystemPromptOptions", { active(); getSystemPromptOptionsFn() })
        put(context, "waitForIdle", { active(); waitForIdleFn() })
        put(context, "newSession", { options: dynamic -> active(); newSessionFn(options) })
        put(context, "fork", { entryId: dynamic, options: dynamic -> active(); forkFn(entryId, options) })
        put(context, "navigateTree", { targetId: dynamic, options: dynamic ->
            active(); navigateTreeFn(targetId, options)
        })
        put(context, "switchSession", { path: dynamic, options: dynamic ->
            active(); switchSessionFn(path, options)
        })
        put(context, "reload", { active(); reloadFn() })
        return context
    }

    fun createToolContext(toolCallId: String, signal: dynamic): dynamic {
        active()
        val context = createContext()
        getter(context, "tools") { active(); getCallableToolsFn() }
        getter(context, "signal") { active(); signal ?: getSignalFn() }
        put(context, "executeTool", { name: String, args: dynamic, options: dynamic ->
            active()
            if (!fn(executeToolFn)) {
                resolved(json(
                    "toolCall" to json("type" to "toolCall", "id" to "$toolCallId/0", "name" to name, "arguments" to json()),
                    "result" to json(
                        "content" to arrayOf(json("type" to "text", "text" to "Nested tool calls are not available in this context")),
                        "details" to json(),
                    ),
                    "isError" to true,
                ))
            } else {
                val request = js("Object").assign(json(), options ?: json())
                if (missing(request.signal)) request.signal = signal
                executeToolFn(toolCallId, name, args, request)
            }
        })
        return context
    }

    /** Stable object for dispatchers that capture context before bindCore. */
    fun eventContext(): dynamic = live

    fun setUIContext(ui: dynamic, mode: dynamic = undefined) {
        active()
        uiHost.bind(ui)
        this.mode = (mode as? String)?.ifEmpty { "print" } ?: "print"
    }

    fun release() {
        if (released) return
        released = true
        releaseRegistrationGeneration(models.runtime, runtime)
        models.clear()
        uiHost.release()
        mode = "print"
    }
}
