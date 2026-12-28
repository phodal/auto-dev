package cc.unitmesh.autodev.host.plugins

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.coding.models.ModelKey
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.ExecutionBinding
import kotlinx.serialization.json.JsonObject
import kotlin.js.json

internal inline fun <T> callJs(block: () -> T): T = try {
    block()
} catch (error: dynamic) {
    if (error is Exception) throw error
    throw IllegalStateException(error?.message as? String ?: js("String")(error) as String)
}

internal fun flag(value: dynamic, name: String): Boolean {
    if (jsTypeOf(value) == "undefined") return false
    require(jsTypeOf(value) == "boolean") { "Expected boolean $name" }
    return value === true
}

internal fun effect(value: String) = when (value) {
    "read" -> Effect.READ
    "write" -> Effect.WRITE
    "process" -> Effect.PROCESS
    else -> throw IllegalArgumentException("Unknown tool effect")
}

internal fun ExecutionBinding.view(): dynamic = js("Object").freeze(json(
    "principal" to principal, "sessionId" to sessionId, "target" to target, "cwd" to workspace
))

private fun commandText(result: dynamic): String {
    if (result == null) return ""
    require(jsTypeOf(result) == "string") { "Command handler must return a string" }
    return result as String
}

/** Stage async JS factories before the synchronous, grant-checked common installation step. */
private class RegistrationPlan(
    private val bridge: JsValues,
    binding: ExecutionBinding,
    private val nativeSignal: () -> dynamic,
) {
    private val context = binding.view()
    private val installs = mutableListOf<SubscriptionScope.() -> Unit>()
    private val disposers = mutableListOf<() -> Unit>()
    private val commandNames = mutableSetOf<String>()
    private val virtualKeys = mutableSetOf<ModelKey>()
    private var registering = true

    // Snapshot this attempt signal so a retained context cannot follow the next prompt.
    private fun invocation(): dynamic = js("Object").freeze(js("Object").assign(json(), context, json(
        "signal" to nativeSignal()
    )))

    private fun checkRegistration() {
        check(registering) { "Extension activation has finished" }
    }

    private fun registerTool(definition: dynamic) {
        checkRegistration()
        val original = definition.execute
        require(jsTypeOf(original) == "function") { "Missing tool execute()" }
        val declared = definition.effect
        val permission = if (jsTypeOf(declared) == "undefined") Effect.READ
            else effect(requireNotNull(declared as? String) { "Expected a string tool effect" })
        val bound = js("Object").assign(json(), definition)
        // Pi extensions receive a fifth, host-owned context argument after the update callback.
        bound.execute = { id: String, args: dynamic, signal: dynamic, update: dynamic ->
            original.call(definition, id, args, signal, update, context)
        }
        val value = bridge.tool(bound, requireContent = true)
        installs.add { tool(value, permission) }
    }

    private fun registerCommand(name: dynamic, options: dynamic) {
        checkRegistration()
        val commandName = name as? String
        require(!commandName.isNullOrEmpty()) {
            "Command registered by extension must have a non-empty string name. Use api.registerCommand(\"name\", { description, handler })."
        }
        require(options != null && jsTypeOf(options.handler) == "function") {
            "Command \"/$commandName\" registered by extension must define handler()."
        }
        val description = options.description
        require(description == null || description is String) { "Expected a command description" }
        require(commandNames.add(commandName)) { "Duplicate command registration: $commandName" }
        val handler = options.handler
        val summary = description as? String ?: ""
        installs.add {
            command(commandName, summary) { call ->
                val ctx = js("Object").freeze(js("Object").assign(json(), context, json(
                    "attemptId" to call.attemptId, "signal" to nativeSignal()
                )))
                commandText(resolve(callJs { handler(call.args, ctx) }))
            }
        }
    }

    private fun registerVirtualModel(definition: dynamic) {
        checkRegistration()
        val provider = definition?.provider as? String
        val id = definition?.id as? String
        require(!provider.isNullOrBlank() && !id.isNullOrBlank()) {
            "Virtual model provider and id must not be empty."
        }
        require(jsTypeOf(definition.route) == "function") {
            "Virtual model $provider/$id needs a route function."
        }
        val key = ModelKey(provider, id)
        require(virtualKeys.add(key)) { "Duplicate virtual model registration: $provider/$id" }
        val route = definition.route
        installs.add {
            virtualModel(key) { call ->
                // signal is a JS-only field and is omitted from the JSON contract.
                val request = asJs(call.toJson())
                request.signal = nativeSignal()
                val choice = resolve(callJs { route.call(definition, js("Object").freeze(request)) })
                require(
                    choice != null && jsTypeOf(choice) == "object" && js("Array").isArray(choice) === false
                ) { "Expected a route choice object" }
                parsePluginRouteChoice(callJs { asObject(choice) })
            }
        }
    }

    private fun on(name: String, handler: dynamic): () -> Unit {
        checkRegistration()
        require(name.isNotBlank() && jsTypeOf(handler) == "function") { "Invalid event subscription" }
        var subscribed = true
        val enabled = { subscribed }
        when (name) {
            "tool_call" -> {
                val live: suspend (PluginToolCall) -> BeforeTool? = { event ->
                    val payload = asJs(event.toJson())
                    val decision = resolve(callJs { handler(payload, invocation()) })
                    require(decision == null ||
                        jsTypeOf(decision) == "object" && js("Array").isArray(decision) === false
                    ) { "Expected a tool_call decision object" }
                    val blocked = decision != null && flag(decision.block, "block")
                    val terminate = decision != null && flag(decision.terminate, "terminate")
                    BeforeTool(blocked, decision?.reason as? String, terminate,
                        if (blocked) null else callJs { asObject(payload.input) })
                }
                installs.add { beforeToolCall(enabled, live) }
            }
            "tool_result" -> {
                val live: suspend (PluginToolResult) -> JsonObject? = { event ->
                    val patch = resolve(callJs { handler(asJs(event.toJson()), invocation()) })
                    if (patch == null) null else callJs { asObject(patch) }
                }
                installs.add { afterToolCall(enabled, live) }
            }
            else -> {
                val live: suspend (AgentEvent) -> Unit = { event ->
                    // An observer only sees its own detached projection, never the executable state.
                    val payload = asJs(event.toJson())
                    if (payload.type == name) resolve(callJs { handler(payload, invocation()) })
                }
                installs.add { subscribe(enabled, live) }
            }
        }
        return { subscribed = false }
    }

    private fun onDispose(handler: dynamic) {
        checkRegistration()
        require(jsTypeOf(handler) == "function") { "Invalid extension disposer" }
        require(handler.constructor?.name != "AsyncFunction") { "Extension disposers must be synchronous" }
        disposers.add {
            val result = callJs { handler() }
            if (result != null && callJs { jsTypeOf(result.then) } == "function") {
                val pending = PendingReleaseFailure("Extension disposers must be synchronous")
                // Assimilate exactly once. Both native promises and foreign thenables can reject later.
                js("Promise").resolve(result).catch { failure: dynamic ->
                    val detail = try {
                        failure?.message as? String ?: js("String")(failure) as String
                    } catch (_: dynamic) {
                        "Extension disposer failed"
                    }
                    pending.onRejection?.invoke(detail)
                }
                throw pending
            }
        }
    }

    suspend fun open(id: String, version: String, activate: dynamic): LoadedPlugin {
        val api: dynamic = json(
            "registerTool" to ::registerTool, "registerCommand" to ::registerCommand,
            "registerVirtualModel" to ::registerVirtualModel,
            "on" to ::on, "onDispose" to ::onDispose, "binding" to context
        )
        try {
            resolve(callJs { activate(js("Object").freeze(api)) })
            registering = false
            return LoadedPlugin(HostPlugin(id, version) {
                check(this is SubscriptionScope)
                for (install in installs) install()
            }, ::release)
        } catch (e: Throwable) {
            registering = false
            try { release() } catch (cleanup: Throwable) { e.addSuppressed(cleanup) }
            throw e
        }
    }

    private fun release() {
        installs.clear()
        var failure: Throwable? = null
        for (dispose in disposers.asReversed()) {
            try { dispose() } catch (e: Throwable) { if (failure == null) failure = e }
        }
        disposers.clear()
        failure?.let { throw it }
    }
}

internal fun JsValues.pluginSource(spec: dynamic, nativeSignal: () -> dynamic): PluginSource {
    val id = requireNotNull(spec.id as? String) { "Missing extension id" }
    val version = requireNotNull(spec.version as? String) { "Missing extension version" }
    require(version.isNotBlank()) { "Empty extension version" }
    val activate = spec.activate
    require(jsTypeOf(activate) == "function") { "Missing extension factory" }
    val format = if (spec.module == true) PluginFormat.JS_MODULE else PluginFormat.BUNDLED
    return PluginSource(id, format) { binding ->
        RegistrationPlan(this, binding, nativeSignal).open(id, version, activate)
    }
}
