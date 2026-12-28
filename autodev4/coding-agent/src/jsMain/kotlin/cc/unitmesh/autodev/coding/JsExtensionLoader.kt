@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import kotlin.js.Promise
import kotlin.js.json

private const val STALE =
    "This extension ctx is stale after session replacement or reload. Do not use a captured pi or command ctx " +
        "after ctx.newSession(), ctx.fork(), ctx.switchSession(), or ctx.reload(). For newSession, fork, and " +
        "switchSession, move post-replacement work into withSession and use the ctx passed to withSession. " +
        "For reload, do not use the old ctx after await ctx.reload()."

private fun jsMap(): dynamic = js("new Map()")
private fun jsList(): dynamic = js("[]")
private fun jsSet(): dynamic = js("new Set()")
private val runtimeIndex: dynamic = js("new WeakMap()")

private fun markdownMessageTypes(options: dynamic): dynamic {
    val types = jsSet()
    val listed = options?.messageTypes
    if (listed == null) {
        types.add("user")
        types.add("assistant")
        types.add("assistant-thinking")
        return types
    }
    for (item in items(listed)) types.add(item)
    return types
}

private fun runtimeOf(exported: dynamic): ExtensionRuntimeState {
    if (exported == null) error("Unknown extension runtime")
    val state = runtimeIndex.get(exported)
    if (state == null) error("Unknown extension runtime")
    return state.unsafeCast<ExtensionRuntimeState>()
}

internal fun extensionRuntimeOrNull(exported: dynamic): ExtensionRuntimeState? {
    if (exported == null) return null
    val state = runtimeIndex.get(exported) ?: return null
    return state.unsafeCast<ExtensionRuntimeState>()
}

private fun eventBusReady(bus: dynamic): Boolean =
    bus != null && jsTypeOf(bus) == "object" &&
        jsTypeOf(bus.on) == "function" && jsTypeOf(bus.emit) == "function"

private fun textOf(failure: dynamic): String {
    val message = failure?.message as? String
    if (!message.isNullOrEmpty()) return message
    if (failure is Throwable) return failure.message ?: "Extension failed"
    return js("String")(failure) as String
}

private fun items(value: dynamic): List<dynamic> =
    if (value == null) emptyList() else List(value.length as Int) { value[it] }

private fun objectSchema(value: dynamic): Boolean =
    value != null && jsTypeOf(value) == "object" && js("Array").isArray(value) != true

private fun thenable(value: dynamic): Boolean =
    value != null && jsTypeOf(value.then) == "function"

/** Distinct wrapper per registration so duplicate callbacks can unsubscribe independently. */
private fun identityHandler(handler: dynamic): dynamic =
    js("(function(fn){return function(){return fn.apply(this,arguments);};})")(handler)

private fun asyncFunction(value: dynamic): Boolean =
    value?.constructor?.name == "AsyncFunction"

private fun syntheticSource(path: String): String? {
    if (path.startsWith("builtin:")) return "builtin"
    if (path.startsWith("<") && path.endsWith(">")) {
        val inner = path.substring(1, path.length - 1)
        return inner.substringBefore(":").ifEmpty { "temporary" }
    }
    return null
}

private fun absolutePath(path: String): Boolean =
    path.startsWith("/") || path.startsWith("\\\\") ||
        (path.length >= 3 && path[1] == ':' && (path[2] == '/' || path[2] == '\\'))

private fun resolvedPath(path: String, cwd: String?): String {
    if (syntheticSource(path) != null || cwd.isNullOrEmpty() || absolutePath(path)) return path
    val separator = if ('\\' in cwd && '/' !in cwd) "\\" else "/"
    val relative = path.removePrefix("./").removePrefix(".\\")
    return cwd.trimEnd('/', '\\') + separator + relative
}

private fun sourceInfo(path: String, resolved: String): dynamic {
    val source = syntheticSource(path) ?: "local"
    val info = json("path" to path, "source" to source, "scope" to "temporary", "origin" to "top-level")
    if (syntheticSource(path) == null) {
        val cut = maxOf(resolved.lastIndexOf('/'), resolved.lastIndexOf('\\'))
        if (cut > 0) info.asDynamic().baseDir = resolved.substring(0, cut)
    }
    return info
}

private fun missingAction(): Nothing {
    error("Extension runtime not initialized. Action methods cannot be called during extension loading.")
}

private fun stackOf(failure: dynamic): dynamic =
    if (failure is Throwable) failure.stack else undefined

private fun missing(value: dynamic): Boolean =
    value == null || jsTypeOf(value) == "undefined"

private fun capabilityOf(value: dynamic): dynamic {
    if (missing(value)) return null
    if (jsTypeOf(value) == "function") return value
    val nested = value.execCommand
    return if (jsTypeOf(nested) == "function") nested.bind(value) else null
}

/** Choose one source at activation. Losing it cannot fall back to a different runtime grant. */
private fun frozenExec(options: dynamic, runtime: ExtensionRuntimeState): () -> dynamic {
    val sources = listOf<() -> dynamic>(
        { options?.execCommand }, { options?.exec }, { runtime.exported.execCommand }, { runtime.exported.exec }
    )
    for (read in sources) {
        val grant = capabilityOf(read()) ?: continue
        var revoked = false
        return {
            if (!revoked && capabilityOf(read()) == null) revoked = true
            if (revoked) null else grant
        }
    }
    return { null }
}

private fun loaderCwd(value: dynamic): String {
    val cwd = value as? String
    return if (cwd.isNullOrEmpty()) "." else cwd
}

private fun abortController(): dynamic = js("new AbortController()")

private fun abortNow(controller: dynamic) {
    if (controller != null) controller.abort()
}

private fun combineSignals(request: dynamic, load: dynamic, lifetime: dynamic, runtime: dynamic): dynamic {
    val signals = jsList()
    if (!missing(request)) signals.push(request)
    signals.push(load)
    if (!missing(lifetime)) signals.push(lifetime)
    signals.push(runtime)
    check(js("typeof AbortSignal !== 'undefined' && typeof AbortSignal.any === 'function'") as Boolean) {
        "Extension exec requires AbortSignal.any"
    }
    return js("AbortSignal").any(signals)
}

/** Shared runtime. Action methods throw until the session runner binds them. */
internal class ExtensionRuntimeState {
    var stale: String? = null
    var leaseRuntime: dynamic = null
    var releaseLeases: Boolean = false
    val unsubscribers = mutableListOf<() -> Unit>()
    val cleanups = mutableListOf<() -> Unit>()
    val listeners: dynamic = jsMap()
    val exported: dynamic
    private val execLife: dynamic = abortController()

    init {
        exported = json(
            "flagValues" to jsMap(),
            "pendingProviderRegistrations" to jsList(),
            "pendingNativeProviderRegistrations" to jsList(),
            "pendingVirtualModelRegistrations" to jsList(),
            "refreshTools" to {},
            "reportError" to { _: dynamic -> },
            "assertActive" to { assertActive() },
            "invalidate" to { message: dynamic -> invalidate(message as? String) },
            "setModel" to { _: dynamic ->
                Promise.reject(js("new Error('Extension runtime not initialized')"))
            }
        )
        val missing = { missingAction() }
        for (name in listOf(
            "sendMessage", "sendUserMessage", "appendEntry", "appendUsage", "setSessionName", "getSessionName",
            "setLabel", "getActiveTools", "getAllTools", "getSettings", "setActiveTools", "getCommands",
            "getThinkingLevel", "setThinkingLevel", "createContext"
        )) exported[name] = missing
        exported.registerProvider = { name: String, config: dynamic, extensionPath: dynamic ->
            exported.pendingProviderRegistrations.push(json(
                "name" to name, "config" to config, "extensionPath" to (extensionPath ?: "<unknown>")
            ))
        }
        exported.registerNativeProvider = { provider: dynamic, extensionPath: dynamic ->
            exported.pendingNativeProviderRegistrations.push(json(
                "provider" to provider, "extensionPath" to (extensionPath ?: "<unknown>")
            ))
        }
        exported.unregisterProvider = { name: String ->
            exported.pendingProviderRegistrations =
                items(exported.pendingProviderRegistrations).filter { it.name != name }.toTypedArray()
            exported.pendingNativeProviderRegistrations =
                items(exported.pendingNativeProviderRegistrations).filter { it.provider.id != name }.toTypedArray()
        }
        exported.registerVirtualModel = { definition: dynamic, extensionPath: dynamic ->
            exported.pendingVirtualModelRegistrations.push(json(
                "definition" to definition, "extensionPath" to (extensionPath ?: "<unknown>")
            ))
        }
        exported.unregisterVirtualModel = { provider: String, id: String ->
            exported.pendingVirtualModelRegistrations = items(exported.pendingVirtualModelRegistrations).filter {
                it.definition.provider != provider || it.definition.id != id
            }.toTypedArray()
        }
        exported.trackEventBusSubscription = { unsubscribe: () -> Unit ->
            track(unsubscribe)
        }
        installMcpRuntime(exported)
        runtimeIndex.set(exported, this)
    }

    fun execFn(): dynamic = if (stale != null) null
        else capabilityOf(exported.execCommand) ?: capabilityOf(exported.exec)

    fun execSignal(): dynamic = execLife?.signal

    fun abortExec() {
        abortNow(execLife)
    }

    fun track(unsubscribe: () -> Unit): () -> Unit {
        var active = true
        lateinit var tracked: () -> Unit
        tracked = {
            if (active) {
                active = false
                unsubscribers.remove(tracked)
                unsubscribe()
            }
        }
        unsubscribers.add(tracked)
        return tracked
    }

    fun trackCleanup(cleanup: () -> Unit): () -> Unit {
        cleanups.add(cleanup)
        return { cleanups.remove(cleanup) }
    }

    fun assertActive() {
        val message = stale ?: return
        error(message)
    }

    fun invalidate(message: String? = null) {
        // Mark stale before abort so abort listeners cannot reenter a captured API.
        val first = stale == null
        if (first) stale = message ?: STALE
        abortExec()
        if (first) {
            for (unsubscribe in unsubscribers.toList()) {
                try {
                    unsubscribe()
                } catch (failure: dynamic) {
                    report(json("event" to "dispose", "error" to textOf(failure)))
                }
            }
            unsubscribers.clear()
            // Session dispose invalidates the runtime without calling loader.dispose().
            for (cleanup in cleanups.asReversed().toList()) cleanup()
            cleanups.clear()
        }
        if (releaseLeases && leaseRuntime != null) {
            releaseRegistrationGeneration(leaseRuntime, exported)
            leaseRuntime = null
        }
    }

    fun emit(channel: String, data: dynamic) {
        val handlers = listeners.get(channel) ?: return
        // Copy first so a handler can subscribe or unsubscribe without skipping neighbors.
        for (handler in items(js("Array").from(handlers))) handler(data)
    }

    fun report(event: dynamic) {
        // The session replaces this callback after activation.
        try {
            exported.reportError(event)
        } catch (_: dynamic) {
            // An error reporter must not interrupt cleanup or create an unhandled rejection.
        }
    }

    fun subscribe(channel: String, handler: dynamic): () -> Unit {
        val registered = identityHandler(handler)
        var list = listeners.get(channel)
        if (list == null) {
            list = jsList()
            listeners.set(channel, list)
        }
        list.push(registered)
        return track {
            val current = listeners.get(channel)
            if (current != null) {
                val index = current.indexOf(registered) as Int
                if (index >= 0) current.splice(index, 1)
                if ((current.length as Int) == 0) listeners.delete(channel)
            }
        }
    }
}

internal class LoadedExtension(val path: String, val resolvedPath: String) {
    var releaseFromSharedRuntime: (() -> Unit)? = null
    val sourceInfo = sourceInfo(path, resolvedPath)
    val handlers: dynamic = jsMap()
    val tools: dynamic = jsMap()
    val commands: dynamic = jsMap()
    val flags: dynamic = jsMap()
    val shortcuts: dynamic = jsMap()
    val messageRenderers: dynamic = jsMap()
    val entryRenderers: dynamic = jsMap()
    val toolRenderers: dynamic = jsList()
    var markdownTransformer: dynamic = null
    val disposers = mutableListOf<() -> Unit>()
    var hidden: Boolean = false
    var replaceable: Boolean = false

    fun export(): dynamic {
        val value = json(
            "path" to path, "resolvedPath" to resolvedPath, "sourceInfo" to sourceInfo,
            "handlers" to handlers, "tools" to tools, "commands" to commands, "flags" to flags,
            "shortcuts" to shortcuts, "messageRenderers" to messageRenderers,
            "entryRenderers" to entryRenderers, "toolRenderers" to toolRenderers
        )
        if (markdownTransformer != null) value.asDynamic().markdownTransformer = markdownTransformer
        if (hidden) value.asDynamic().hidden = true
        if (replaceable) value.asDynamic().replaceable = true
        return value
    }
}

/** Isolate one factory: pending runtime writes commit only after a successful load. */
internal class ExtensionLoad(
    private val extension: LoadedExtension,
    private val runtime: ExtensionRuntimeState,
    private val eventBus: dynamic = null,
    private val borrowed: Boolean = false,
    private val cwd: String = ".",
    private val execOf: () -> dynamic = { runtime.execFn() },
    private val lifetime: dynamic = null,
) {
    private val pendingFlags: dynamic = jsMap()
    private val pendingFlagWrites: dynamic = jsSet()
    private val pendingChanges = mutableListOf<() -> Unit>()
    private val subscriptions = mutableListOf<() -> Unit>()
    private val pendingRegistrations = mutableListOf<Pair<String, dynamic>>()
    private val cleanupUntrack = mutableListOf<() -> Unit>()
    private var state = "loading"
    private val shared = runtime.exported
    private val loadLife: dynamic = abortController()

    private fun assertActive() {
        if (state == "disposed") error("Extension has been disposed")
        if (state == "failed") {
            error("Extension \"${extension.path}\" failed to load and its API is no longer active.")
        }
        runtime.assertActive()
        if (lifetime?.aborted == true) error("Extension loader has been disposed")
    }

    private fun runExec(command: dynamic, args: dynamic, execOptions: dynamic): Promise<dynamic> = try {
        assertActive()
        val run = execOf()
        check(jsTypeOf(run) == "function") { "Extension exec is not authorized" }
        val requested = execOptions?.cwd as? String
        val workdir = if (!requested.isNullOrEmpty()) requested else cwd
        val mapped = json("cwd" to workdir)
        if (!missing(execOptions?.timeout)) mapped.asDynamic().timeout = execOptions.timeout
        if (!missing(execOptions?.maxBuffer)) mapped.asDynamic().maxBuffer = execOptions.maxBuffer
        val signal = combineSignals(execOptions?.signal, loadLife.signal, lifetime, runtime.execSignal())
        if (!missing(signal)) mapped.asDynamic().signal = signal
        val argv = if (missing(args)) jsList() else args
        // Preserve host rejection types and attached diagnostics across the JS boundary.
        js("Promise").resolve(run(command, argv, workdir, mapped))
    } catch (failure: dynamic) {
        js("Promise").reject(failure)
    }

    private fun applyRuntimeChange(change: () -> Unit) {
        if (state == "loading") pendingChanges.add(change) else change()
    }

    // Before runner binding, a caller-owned runtime can collect several loaders' registrations.
    // Track the object, not its name. Another loader can register the same provider later.
    private fun register(queue: String, change: () -> Unit) = applyRuntimeChange {
        val start = if (borrowed) shared[queue].length as Int else 0
        change()
        if (borrowed && (shared[queue].length as Int) > start) {
            pendingRegistrations.add(queue to shared[queue][start])
        }
    }

    private fun report(event: String, failure: dynamic) {
        runtime.report(json(
            "extensionPath" to extension.path, "event" to event, "error" to textOf(failure),
            "stack" to stackOf(failure)
        ))
    }

    private fun reportMessage(event: String, message: String) {
        runtime.report(json("extensionPath" to extension.path, "event" to event, "error" to message))
    }

    private fun runDisposer(disposer: dynamic) {
        try {
            val result = disposer()
            if (thenable(result)) {
                js("Promise").resolve(result).catch { failure: dynamic ->
                    report("dispose", failure)
                    undefined
                }
                reportMessage("dispose", "Extension disposers must be synchronous")
            }
        } catch (failure: dynamic) {
            report("dispose", failure)
        }
    }

    private fun release() {
        abortNow(loadLife)
        // A throwing event-bus unsubscribe must not skip onDispose or hide the factory error.
        for (unsubscribe in subscriptions.toList()) {
            try {
                unsubscribe()
            } catch (failure: dynamic) {
                report("dispose", failure)
            }
        }
        subscriptions.clear()
        for ((queue, registration) in pendingRegistrations) {
            val index = shared[queue].indexOf(registration) as Int
            if (index >= 0) shared[queue].splice(index, 1)
        }
        pendingRegistrations.clear()
        for (cleanup in extension.disposers.asReversed().toList()) cleanup()
        extension.disposers.clear()
        for (untrack in cleanupUntrack) untrack()
        cleanupUntrack.clear()
        pendingChanges.clear()
        pendingFlags.clear()
        pendingFlagWrites.clear()
        extension.tools.clear()
        extension.commands.clear()
        extension.handlers.clear()
        extension.flags.clear()
        extension.shortcuts.clear()
        extension.messageRenderers.clear()
        extension.entryRenderers.clear()
        extension.toolRenderers.length = 0
        extension.markdownTransformer = null
    }

    val api: dynamic = json(
        "on" to { event: String, handler: dynamic ->
            assertActive()
            require(jsTypeOf(handler) == "function") { "Invalid event handler" }
            var list = extension.handlers.get(event)
            if (list == null) {
                list = jsList()
                extension.handlers.set(event, list)
            }
            val registeredHandler = identityHandler(handler)
            list.push(registeredHandler)
            val unsubscribe: () -> Unit = {
                val handlers = extension.handlers.get(event)
                if (handlers != null) {
                    val index = handlers.indexOf(registeredHandler) as Int
                    if (index >= 0) handlers.splice(index, 1)
                    if ((handlers.length as Int) == 0) extension.handlers.delete(event)
                }
            }
            unsubscribe
        },
        "registerTool" to { tool: dynamic ->
            assertActive()
            if (!objectSchema(tool?.parameters)) {
                error(
                    "Tool \"${tool?.name}\" registered by extension \"${extension.path}\" must define an object parameter schema."
                )
            }
            extension.tools.set(tool.name, json("definition" to tool, "sourceInfo" to extension.sourceInfo))
            shared.refreshTools()
        },
        "registerCommand" to { name: dynamic, options: dynamic ->
            assertActive()
            if ((name as? String).isNullOrEmpty()) {
                error(
                    "Command registered by extension \"${extension.path}\" must have a non-empty string name. Use pi.registerCommand(\"name\", { description, handler })."
                )
            }
            if (jsTypeOf(options?.handler) != "function") {
                error("Command \"/$name\" registered by extension \"${extension.path}\" must define handler().")
            }
            extension.commands.set(name, js("Object").assign(json("name" to name, "sourceInfo" to extension.sourceInfo), options))
        },
        "registerFlag" to { name: String, options: dynamic ->
            assertActive()
            val type = options?.type as? String
            val defaultValue = if (options == null) undefined else options.default
            if (jsTypeOf(defaultValue) != "undefined" && (type == null || jsTypeOf(defaultValue) != type)) {
                error("Invalid default for flag \"$name\": expected ${type ?: "undefined"}, got ${jsTypeOf(defaultValue)}")
            }
            extension.flags.set(name, js("Object").assign(json("name" to name, "extensionPath" to extension.path), options))
            if (jsTypeOf(defaultValue) != "undefined" && shared.flagValues.has(name) != true) {
                if (state == "loading") {
                    if (pendingFlags.has(name) != true) pendingFlags.set(name, defaultValue)
                } else shared.flagValues.set(name, defaultValue)
            }
        },
        "getFlag" to { name: String ->
            assertActive()
            if (extension.flags.has(name) != true) undefined
            else if (state == "loading" && pendingFlagWrites.has(name) == true) pendingFlags.get(name)
            else if (shared.flagValues.has(name) == true) shared.flagValues.get(name) else pendingFlags.get(name)
        },
        "onDispose" to { handler: dynamic ->
            require(jsTypeOf(handler) == "function") { "Invalid extension disposer" }
            require(!asyncFunction(handler)) { "Extension disposers must be synchronous" }
            if (state == "loading" && (runtime.stale != null || lifetime?.aborted == true)) {
                // A pending async factory acquired a resource while its loader was being closed.
                runDisposer(handler)
            } else {
                assertActive()
                var active = true
                val cleanup = {
                    if (active) {
                        active = false
                        runDisposer(handler)
                    }
                }
                extension.disposers.add(cleanup)
                cleanupUntrack.add(runtime.trackCleanup(cleanup))
            }
            Unit
        },
        "registerProvider" to { providerOrName: dynamic, config: dynamic ->
            assertActive()
            if (providerOrName is String) {
                require(config != null) { "Provider config is required when registering by name" }
                register("pendingProviderRegistrations") { shared.registerProvider(providerOrName, config, extension.path) }
            } else register("pendingNativeProviderRegistrations") { shared.registerNativeProvider(providerOrName, extension.path) }
        },
        "unregisterProvider" to { name: String ->
            assertActive()
            applyRuntimeChange { shared.unregisterProvider(name) }
        },
        "registerVirtualModel" to { definition: dynamic ->
            assertActive()
            // Resolve the active context at route time. A retired factory cannot reuse its old host.
            require(jsTypeOf(definition?.route) == "function") { "A virtual model must define a route" }
            val route = { request: dynamic ->
                assertActive()
                definition.route(publicRouteRequest(request), shared.createContext())
            }
            val bound = js("Object").assign(json(), definition, json("route" to route))
            register("pendingVirtualModelRegistrations") { shared.registerVirtualModel(bound, extension.path) }
        },
        "unregisterVirtualModel" to { provider: String, id: String ->
            assertActive()
            applyRuntimeChange { shared.unregisterVirtualModel(provider, id) }
        }
    )

    init {
        installMcpApi(api, shared, extension.path, ::assertActive, { cleanup -> api.onDispose(cleanup) }, ::applyRuntimeChange)
        for (name in listOf(
            "sendMessage", "sendUserMessage", "appendEntry", "appendUsage", "setSessionName", "getSessionName",
            "setLabel", "getActiveTools", "getAllTools", "getSettings", "setActiveTools", "getCommands",
            "setModel", "getThinkingLevel", "setThinkingLevel"
        )) {
            api[name] = { first: dynamic, second: dynamic ->
                assertActive()
                shared[name](first, second)
            }
        }
        api.events = json(
            "emit" to { channel: String, data: dynamic ->
                assertActive()
                if (eventBusReady(eventBus)) eventBus.emit(channel, data) else runtime.emit(channel, data)
            },
            "on" to { channel: String, handler: dynamic ->
                assertActive()
                require(jsTypeOf(handler) == "function") { "Invalid event handler" }
                val reporting: (dynamic) -> Unit = { data ->
                    try {
                        val result = handler(data)
                        if (thenable(result)) {
                            js("Promise").resolve(result).catch { failure: dynamic ->
                                report("events:$channel", failure)
                                undefined
                            }
                        }
                    } catch (failure: dynamic) {
                        report("events:$channel", failure)
                    }
                }
                val unsubscribe = if (eventBusReady(eventBus)) {
                    val stop = eventBus.on(channel, reporting)
                    runtime.track { stop() }
                } else runtime.subscribe(channel, reporting)
                if (state == "loading" || borrowed) subscriptions.add(unsubscribe)
                unsubscribe
            }
        )
        api.registerShortcut = { shortcut: dynamic, options: dynamic ->
            assertActive()
            extension.shortcuts.set(
                shortcut,
                js("Object").assign(json("shortcut" to shortcut, "extensionPath" to extension.path), options)
            )
        }
        api.registerToolRenderer = { resolver: dynamic ->
            assertActive()
            require(jsTypeOf(resolver) == "function") { "Expected a tool renderer resolver" }
            extension.toolRenderers.push(resolver)
        }
        api.registerMessageRenderer = { customType: dynamic, renderer: dynamic ->
            assertActive()
            extension.messageRenderers.set(customType, renderer)
        }
        api.registerMarkdownTransformer = { transformer: dynamic, options: dynamic ->
            assertActive()
            extension.markdownTransformer = json(
                "transformer" to transformer, "messageTypes" to markdownMessageTypes(options)
            )
        }
        api.registerEntryRenderer = { customType: dynamic, renderer: dynamic ->
            assertActive()
            extension.entryRenderers.set(customType, renderer)
        }
        api.exec = { command: dynamic, args: dynamic, execOptions: dynamic ->
            runExec(command, args, execOptions)
        }
        api.setFlag = { name: String, value: dynamic ->
            assertActive()
            if (extension.flags.has(name) == true) {
                val type = extension.flags.get(name)?.type as? String
                if (type != null && value != null && jsTypeOf(value) != type) {
                    error("Invalid value for flag \"$name\": expected $type, got ${jsTypeOf(value)}")
                }
                if (state == "loading") {
                    pendingFlags.set(name, value)
                    pendingFlagWrites.add(name)
                } else shared.flagValues.set(name, value)
            }
        }
    }

    fun commit() {
        if (state != "loading") return
        runtime.assertActive()
        js("Array").from(pendingFlags.keys()).unsafeCast<Array<String>>().forEach { name ->
            // Defaults keep the first shared value. Explicit setFlag writes replace it.
            if (pendingFlagWrites.has(name) == true || shared.flagValues.has(name) != true) {
                shared.flagValues.set(name, pendingFlags.get(name))
            }
        }
        for (change in pendingChanges) change()
        state = "active"
        pendingChanges.clear()
        pendingFlags.clear()
        pendingFlagWrites.clear()
        if (!borrowed) subscriptions.clear()
        else extension.releaseFromSharedRuntime = {
            state = "disposed"
            extension.releaseFromSharedRuntime = null
            release()
        }
    }

    fun discard() {
        if (state != "loading") return
        state = "failed"
        release()
    }
}

/** Shared by the resource loader and jsLoadExtensionFromFactory. Commit only after a live success. */
private suspend fun initializeExtension(
    path: String,
    resolved: String,
    runtime: ExtensionRuntimeState,
    eventBus: dynamic,
    named: dynamic,
    activate: suspend (dynamic) -> Unit,
    borrowed: Boolean = false,
    cwd: String = ".",
    execOf: () -> dynamic = { runtime.execFn() },
    lifetime: dynamic = null,
    alive: () -> Boolean = { true },
): LoadedExtension? {
    val extension = LoadedExtension(path, resolved)
    if (named != null && named.hidden == true) extension.hidden = true
    if (named != null && named.replaceable == true) extension.replaceable = true
    runtime.assertActive()
    val load = ExtensionLoad(extension, runtime, eventBus, borrowed, cwd, execOf, lifetime)
    try {
        activate(load.api)
        if (!alive()) {
            load.discard()
            return null
        }
        load.commit()
        return extension
    } catch (failure: dynamic) {
        load.discard()
        throw failure
    }
}

/**
 * Explicit trusted factories and paths only. Never discovers workspace extensions.
 * The host supplies module activation; this class owns registration, isolation and reload.
 */
@JsExport
class JsExtensionLoader(private val options: dynamic) {
    private val borrowed = options.runtime != null
    private var runtime = if (borrowed) runtimeOf(options.runtime) else ExtensionRuntimeState()
    private var extensions = mutableListOf<LoadedExtension>()
    private var errors = mutableListOf<dynamic>()
    private var epoch = 0
    private var closed = false
    private var loading = false
    private var execLifetime: dynamic = abortController()
    private var execGrant: () -> dynamic = { null }

    private fun currentCwd(): String = loaderCwd(options.cwd ?: runtime.exported.cwd)

    fun getExtensions(): dynamic = json(
        "extensions" to extensions.map { it.export() }.toTypedArray(),
        "errors" to errors.toTypedArray(),
        "warnings" to jsList(),
        "runtime" to runtime.exported
    )

    fun getSkills(): dynamic {
        val loaded = if (options.resourceLoader?.getSkills == null) null else options.resourceLoader.getSkills()
        return loaded ?: json("skills" to jsList(), "diagnostics" to jsList())
    }

    fun getPrompts(): dynamic {
        val loaded = if (options.resourceLoader?.getPrompts == null) null else options.resourceLoader.getPrompts()
        if (loaded == null) return json("prompts" to jsList(), "diagnostics" to jsList())
        if (loaded.prompts != null) return loaded
        return json(
            "prompts" to (loaded.templates ?: jsList()),
            "diagnostics" to (loaded.diagnostics ?: jsList()),
        )
    }

    fun getAgentsFiles(): dynamic =
        if (options.resourceLoader?.getAgentsFiles == null) json("agentsFiles" to jsList())
        else options.resourceLoader.getAgentsFiles()

    fun getSystemPrompt(): dynamic =
        if (options.resourceLoader?.getSystemPrompt == null) undefined
        else options.resourceLoader.getSystemPrompt()

    fun getAppendSystemPrompt(): dynamic =
        if (options.resourceLoader?.getAppendSystemPrompt == null) jsList()
        else options.resourceLoader.getAppendSystemPrompt()

    fun reload(): Promise<dynamic> = startPromise {
        check(!closed) { "Extension loader has been disposed" }
        check(!loading) { "Wait for the current reload to finish before reloading." }
        loading = true
        val token = ++epoch
        try {
            if (borrowed) runtime.assertActive()
            abortNow(execLifetime)
            if (options.resourceLoader?.reload != null) resolve(options.resourceLoader.reload())
            if (!alive(token)) return@startPromise undefined
            val paths = if (jsTypeOf(options.discoverPaths) == "function") {
                resolve(options.discoverPaths())
            } else options.paths
            if (!alive(token)) return@startPromise undefined
            retire()
            if (!alive(token)) return@startPromise undefined
            if (borrowed) runtime.assertActive() else runtime = ExtensionRuntimeState()
            execLifetime = abortController()
            extensions = mutableListOf()
            errors = mutableListOf()
            // Bind this generation only. Mutating options or runtime cannot widen a live grant.
            execGrant = frozenExec(options, runtime)
            loadAll(token, paths)
            if (!alive(token)) retire()
            undefined
        } catch (failure: dynamic) {
            // Abort already killed the previous command scope. Retire so the snapshot cannot
            // list a dead generation, and an owned runtime cannot keep running commands.
            if (alive(token)) {
                retire()
                errors.clear()
                execGrant = { null }
            }
            throw failure
        } finally {
            loading = false
        }
    }

    fun dispose(): Promise<dynamic> = startPromise {
        closed = true
        epoch += 1
        retire()
        undefined
    }

    private fun alive(token: Int) = !closed && epoch == token

    private fun retire() {
        abortNow(execLifetime)
        if (borrowed) {
            for (entry in extensions.asReversed().toList()) entry.releaseFromSharedRuntime?.invoke()
        } else {
            runtime.releaseLeases = true
            runtime.invalidate()
        }
        extensions.clear()
    }

    private suspend fun loadAll(token: Int, paths: dynamic) {
        for (path in items(paths)) {
            if (!alive(token)) return
            loadPath(path as String, token)
        }
        var index = 0
        for (input in items(options.factories) + items(options.extensionFactories)) {
            if (!alive(token)) return
            index += 1
            loadFactory(input, index, token)
        }
    }

    private suspend fun loadPath(path: String, token: Int) {
        try {
            val activate = options.activate
            val factory = if (jsTypeOf(activate) == "function") null else {
                require(jsTypeOf(options.importer) == "function") { "Expected an extension importer" }
                val module = resolve(options.importer(path))
                if (!alive(token)) return
                if (jsTypeOf(module?.default) != "function") {
                    errors.add(json("path" to path, "error" to "Extension does not export a valid factory function: $path"))
                    return
                }
                module.default
            }
            val extension = initializeExtension(
                path, resolvedPath(path, options.cwd as? String), runtime, options.eventBus, null,
                { api ->
                    if (factory == null) resolve(activate(path, api)) else {
                        val cleanup = resolve(factory(api))
                        if (jsTypeOf(cleanup) == "function") resolve(api.onDispose(cleanup))
                    }
                },
                borrowed, currentCwd(), execGrant, execLifetime.signal,
            ) { alive(token) }
            if (extension != null && alive(token)) extensions.add(extension)
        } catch (failure: dynamic) {
            if (alive(token)) errors.add(json("path" to path, "error" to "Failed to load extension: ${textOf(failure)}"))
        }
    }

    private suspend fun loadFactory(input: dynamic, index: Int, token: Int) {
        val named = input != null && jsTypeOf(input) != "function"
        val factory = if (named) input.factory else input
        val path = when {
            named && input.path is String -> input.path as String
            named && input.name is String -> "<inline:${input.name}>"
            else -> "<inline:$index>"
        }
        try {
            require(jsTypeOf(factory) == "function") { "Extension does not export a valid factory function: $path" }
            val extension = initializeExtension(
                path, path, runtime, options.eventBus, if (named) input else null,
                { api -> resolve(factory(api)) },
                borrowed, currentCwd(), execGrant, execLifetime.signal,
            ) { alive(token) }
            if (extension != null && alive(token)) extensions.add(extension)
        } catch (failure: dynamic) {
            if (alive(token)) errors.add(json("path" to path, "error" to textOf(failure)))
        }
    }
}

@JsExport
fun jsCreateExtensionRuntime(): dynamic = ExtensionRuntimeState().exported

@JsExport
fun jsLoadExtensionFromFactory(
    factory: dynamic,
    runtime: dynamic,
    extensionPath: String,
    eventBus: dynamic,
    options: dynamic = undefined,
): Promise<dynamic> = startPromise {
    val state = runtimeOf(runtime)
    state.assertActive()
    require(jsTypeOf(factory) == "function") {
        "Extension does not export a valid factory function: $extensionPath"
    }
    val path = extensionPath.ifEmpty { "<inline>" }
    val cwd = loaderCwd(options?.cwd ?: runtime.cwd)
    val grant = frozenExec(options, state)
    initializeExtension(
        path, path, state, eventBus, null, { api -> resolve(factory(api)) },
        false, cwd, grant,
    )!!.export()
}
