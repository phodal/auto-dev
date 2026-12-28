package cc.unitmesh.autodev.host.jvm.plugins

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.BeforeTool
import cc.unitmesh.autodev.agent.toJson
import cc.unitmesh.autodev.ai.ToolDeclaration
import cc.unitmesh.autodev.ai.string
import cc.unitmesh.autodev.coding.models.ModelKey
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.plugins.HostPlugin
import cc.unitmesh.autodev.host.plugins.PluginRouteCall
import cc.unitmesh.autodev.host.plugins.PluginRouteChoice
import cc.unitmesh.autodev.host.plugins.PluginScope
import cc.unitmesh.autodev.host.plugins.parsePluginRouteChoice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import java.util.concurrent.CompletionStage
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer

/** ServiceLoader entry point for trusted JVM extensions. Declare contributions during activate only. */
interface JavaExtension {
    fun id(): String
    fun version(): String
    fun activate(api: JavaExtensionApi)
}

interface JavaExtensionApi {
    val binding: ExecutionBinding

    fun registerTool(name: String, description: String, parametersJson: String, effect: Effect, handler: JavaTool)

    /**
     * Register an operator-invoked command. The host never runs it from a model turn or prompt text.
     * Declare the name during activate only. The grant must list the same command independently of tools.
     */
    fun registerCommand(name: String, description: String, handler: JavaCommand)

    /**
     * Register a virtual model router. The grant must list the same provider and id.
     * The router receives only the host-approved route JSON and must return a physical target choice.
     */
    fun registerVirtualModel(provider: String, id: String, router: JavaModelRouter)

    /** Observe a Pi agent event as JSON. Run the returned action to remove just this subscription. */
    fun on(event: String, handler: Consumer<String>): Runnable

    /** Return a JSON decision with optional input, block, reason and terminate fields. */
    fun onToolCall(handler: JavaToolHook): Runnable

    /** Return a JSON presentation patch. A null result preserves the previous value. */
    fun onToolResult(handler: JavaToolHook): Runnable

    fun onDispose(action: Runnable)
}

fun interface JavaToolHook {
    fun apply(eventJson: String): CompletionStage<String?>
}

/**
 * Return promptly. The stage resolves to route-choice JSON: {model:{provider,id}, thinkingLevel?}.
 * Request JSON never includes messages, endpoints, headers, credentials or the abort signal.
 */
fun interface JavaModelRouter {
    fun route(requestJson: String): CompletionStage<String>
}

internal suspend fun JavaModelRouter.invokeJavaRoute(call: PluginRouteCall): PluginRouteChoice {
    check(!call.signal.aborted) { "Operation aborted" }
    val result = try {
        callJava { route(call.toJson().toString()) }.awaitJava()
    } catch (failure: CancellationException) {
        currentCoroutineContext().ensureActive()
        error("Operation aborted")
    }
    val parsed = Json.parseToJsonElement(checkNotNull(result) { "Missing route result" })
    require(parsed is JsonObject) { "Expected a route choice object" }
    return parsePluginRouteChoice(parsed)
}

private suspend fun JavaToolHook.invokeHook(event: JsonObject): JsonObject? =
    callJava { apply(event.toString()) }.awaitJava()?.let { Json.parseToJsonElement(it).jsonObject }

fun JavaExtension.asHostPlugin(): HostPlugin {
    val pluginId = callJava { id() }
    val pluginVersion = callJava { version() }
    return HostPlugin(pluginId, pluginVersion) {
        val api = Activation(this)
        try {
            callJava { activate(api) }
        } finally {
            api.finish()
        }
    }
}

private class Activation(scope: PluginScope) : JavaExtensionApi {
    override val binding = scope.binding
    private val owner = Thread.currentThread()
    private var installing: PluginScope? = scope

    fun finish() {
        installing = null
    }

    private fun scope(): PluginScope {
        check(Thread.currentThread() === owner) { "Register on the activation thread" }
        return checkNotNull(installing) { "Extension activation has finished" }
    }

    override fun registerTool(
        name: String, description: String, parametersJson: String, effect: Effect, handler: JavaTool
    ) {
        val scope = scope()
        val parameters = Json.parseToJsonElement(parametersJson)
        require(parameters is JsonObject) { "Tool $name must define an object parameter schema" }
        scope.tool(AgentTool(ToolDeclaration(name, description, parameters)) { id, args, signal, update ->
            handler.invokeTool(id, args, signal, update)
        }, effect)
    }

    override fun registerCommand(name: String, description: String, handler: JavaCommand) {
        val scope = scope()
        require(name.isNotBlank()) { "Command name must be a non-empty string" }
        scope.command(name, description) { call -> handler.invokeJavaCommand(call) }
    }

    override fun registerVirtualModel(provider: String, id: String, router: JavaModelRouter) {
        val scope = scope()
        require(provider.isNotBlank() && id.isNotBlank()) { "Virtual model provider and id must not be empty" }
        scope.virtualModel(ModelKey(provider, id)) { call -> router.invokeJavaRoute(call) }
    }

    override fun on(event: String, handler: Consumer<String>): Runnable {
        require(event != "tool_call" && event != "tool_result") { "Use a dedicated tool hook" }
        val listener = AtomicReference<Consumer<String>?>(handler)
        scope().subscribe { value ->
            val current = listener.get() ?: return@subscribe
            val payload = value.toJson()
            if (payload.string("type") == event) {
                // Preserve observer order while allowing stop to interrupt a cooperative blocking Consumer.
                runInterruptible(Dispatchers.IO) { callJava { current.accept(payload.toString()) } }
            }
        }
        return Runnable { listener.set(null) }
    }

    override fun onToolCall(handler: JavaToolHook): Runnable {
        val current = AtomicReference<JavaToolHook?>(handler)
        scope().beforeToolCall { event ->
            val decision = current.get()?.invokeHook(event.toJson()) ?: return@beforeToolCall null
            fun flag(name: String): Boolean {
                val value = decision[name] ?: return false
                require(value == JsonPrimitive(true) || value == JsonPrimitive(false)) { "Expected flag: $name" }
                return value.jsonPrimitive.boolean
            }
            BeforeTool(flag("block"), decision.string("reason"), flag("terminate"), decision["input"]?.jsonObject)
        }
        return Runnable { current.set(null) }
    }

    override fun onToolResult(handler: JavaToolHook): Runnable {
        val current = AtomicReference<JavaToolHook?>(handler)
        scope().afterToolCall { event -> current.get()?.invokeHook(event.toJson()) }
        return Runnable { current.set(null) }
    }

    override fun onDispose(action: Runnable) = scope().onDispose { callJava { action.run() } }
}
