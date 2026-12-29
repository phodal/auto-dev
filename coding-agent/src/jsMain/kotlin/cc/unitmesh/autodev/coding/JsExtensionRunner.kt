@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import kotlin.js.Promise
import kotlin.js.json

/** Standalone host for a single generation. SDK sessions share the same event dispatcher. */
@JsExport
fun jsCreateExtensionRunner(
    extensions: Array<dynamic>, runtime: dynamic, cwd: String, sessionManager: dynamic, modelRegistry: dynamic,
): dynamic {
    val state = requireNotNull(extensionRuntimeOrNull(runtime)) { "Expected an extension runtime" }
    state.assertActive()
    val records = extensions.copyOf()
    val errors = mutableSetOf<dynamic>()
    var active = true
    fun guard() {
        state.assertActive()
        check(active) { "Extension runner has been disposed" }
    }
    fun report(event: dynamic) {
        if (!active) return
        for (listener in errors.toList()) listener(event)
    }
    val binding = JsRunnerContext(runtime, cwd, sessionManager, modelRegistry, ::guard)
    val index = JsExtensionIndex(records, runtime, ::guard) { binding.eventContext().hasUI == true }
    val dispatch = JsExtensionDispatch(records, binding.eventContext(), ::guard, ::report)
    val mcp = McpRegistrationEvents(runtime, dispatch)
    binding.uiHost.emit = { event -> dispatch.emit(event) }
    runtime.reportError = ::report
    state.trackCleanup {
        active = false
        mcp.close()
        errors.clear()
        binding.release()
    }
    val api: dynamic = json(
        "bindCore" to { actions: dynamic, context: dynamic, providers: dynamic ->
            binding.bindCore(actions, context, providers)
        },
        "bindCommandContext" to { actions: dynamic -> binding.bindCommandContext(actions) },
        "createContext" to { binding.createContext() },
        "createCommandContext" to { binding.createCommandContext() },
        "createToolContext" to { id: String, signal: dynamic -> binding.createToolContext(id, signal) },
        "setUIContext" to { ui: dynamic, mode: dynamic -> binding.setUIContext(ui, mode) },
        "getUIContext" to { guard(); binding.eventContext().ui },
        "hasUI" to { guard(); binding.eventContext().hasUI },
        "getModelRegistry" to { guard(); binding.eventContext().modelRegistry },
        "getActiveTools" to { guard(); runtime.getActiveTools() },
        "shutdown" to { guard(); binding.eventContext().shutdown() },
        "onError" to { listener: dynamic ->
            guard()
            require(jsTypeOf(listener) == "function") { "Expected an error listener" }
            errors.add(listener)
            val unsubscribe: () -> Unit = { errors.remove(listener) }
            unsubscribe
        },
        "emitError" to ::report,
        "reportUnhandledMcpServers" to mcp::reportUnhandled,
        "invalidate" to { message: dynamic -> state.invalidate(message as? String) },
        "dispose" to { state.invalidate() },
    )
    val runner: dynamic = js("Object").assign(api, index.api(), dispatch.api())
    runner.hasHandlers = { name: String ->
        guard()
        dispatch.hasHandlers(name)
    }
    return runner
}

@JsExport
fun jsEmitSessionShutdownEvent(runner: dynamic, event: dynamic): Promise<Boolean> = startPromise {
    if (runner.hasHandlers("session_shutdown") != true) return@startPromise false
    resolve(runner.emit(event))
    true
}

/** Query already-authorized handlers. The host decides how to apply or persist their response. */
@JsExport
fun jsEmitProjectTrustEvent(result: dynamic, event: dynamic, context: dynamic): Promise<dynamic> = startPromise {
    val state = requireNotNull(extensionRuntimeOrNull(result?.runtime)) { "Expected an extension runtime" }
    state.assertActive()
    val errors = mutableListOf<dynamic>()
    val records = result.extensions.unsafeCast<Array<dynamic>>()
    val handlers = records.flatMap { extension ->
        val callbacks = extension.handlers.get("project_trust") ?: emptyArray<dynamic>()
        js("Array").from(callbacks).unsafeCast<Array<dynamic>>().map { Pair(extension.path, it) }
    }
    for ((path, handle) in handlers) {
        state.assertActive()
        try {
            val answer = resolve(handle(event, context))
            state.assertActive()
            if (answer?.trusted == "undecided") continue
            require(answer?.trusted == "yes" || answer?.trusted == "no") { "Invalid project trust decision" }
            return@startPromise json("result" to answer, "errors" to errors.toTypedArray())
        } catch (failure: dynamic) {
            state.assertActive()
            errors.add(json(
                "extensionPath" to path, "event" to event.type, "error" to extensionErrorMessage(failure),
                "stack" to if (failure is Throwable) failure.stack else undefined,
            ))
        }
    }
    json("errors" to errors.toTypedArray())
}
