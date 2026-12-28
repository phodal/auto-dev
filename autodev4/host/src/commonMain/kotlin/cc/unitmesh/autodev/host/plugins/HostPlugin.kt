package cc.unitmesh.autodev.host.plugins

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.BeforeTool
import cc.unitmesh.autodev.agent.EventSink
import cc.unitmesh.autodev.coding.models.ModelKey
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.Registration
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonObject

/** Ports and their consumers share this token. A matching string alone cannot forge a typed service. */
class ServiceKey<T : Any>(val name: String) {
    init { require(name.isNotBlank()) }
}

/** Host policy for trusted in-process code, fixed for the lifetime of one ExecutionHost. */
class PluginGrant(
    val id: String,
    tools: Map<String, Effect> = emptyMap(),
    val observeEvents: Boolean = false,
    interceptTools: Set<String> = emptySet(),
    commands: Set<String> = emptySet(),
    virtualModels: Set<ModelKey> = emptySet(),
) {
    val tools = tools.toMap()
    val interceptTools = interceptTools.toSet()
    val commands = commands.toSet()
    val virtualModels = virtualModels.toSet()

    init {
        require(this.interceptTools.none { it.isBlank() }) { "Invalid tool name" }
        this.commands.forEach(::requirePluginCommandName)
        this.virtualModels.forEach { key ->
            require(key.provider.isNotBlank() && key.id.isNotBlank() && key.type == "chat") {
                "Invalid virtual model"
            }
        }
    }
}

/** Installation declares contributions synchronously. Capture resolved services in the tool callbacks. */
class HostPlugin(
    val id: String,
    val version: String,
    requires: Set<ServiceKey<*>> = emptySet(),
    provides: Set<ServiceKey<*>> = emptySet(),
    internal val install: PluginScope.() -> Unit
) {
    init { require(id.isNotBlank() && '@' !in id && version.isNotBlank()) }
    internal val requires = requires.toSet()
    internal val provides = provides.toSet()
}

interface PluginScope {
    val binding: ExecutionBinding
    fun <T : Any> service(key: ServiceKey<T>): T
    fun <T : Any> provide(key: ServiceKey<T>, value: T)
    fun tool(tool: AgentTool, effect: Effect)
    fun command(name: String, description: String, handler: suspend (PluginCommandCall) -> String)
    fun virtualModel(key: ModelKey, route: suspend (PluginRouteCall) -> PluginRouteChoice)
    fun beforeToolCall(handler: suspend (PluginToolCall) -> BeforeTool?)
    fun afterToolCall(handler: suspend (PluginToolResult) -> JsonObject?)
    fun subscribe(listener: EventSink)
    fun onDispose(action: () -> Unit)
}

/** Unloads the whole dependency graph it installed. Stale handles cannot unload a replacement. */
class PluginHandle internal constructor(private val unload: suspend () -> Boolean) {
    suspend fun dispose(): Boolean = unload()
}

internal class PluginSet {
    val token = Any()
    val descriptors = mutableListOf<PluginDescriptor>()
    val tools = mutableListOf<Registration>()
    val commands = mutableListOf<PluginCommand>()
    // Readers may retain a descriptor view while a new generation releases the handlers.
    val commandDescriptors = mutableListOf<PluginCommandDescriptor>()
    val routers = mutableMapOf<ModelKey, suspend (PluginRouteCall) -> PluginRouteChoice>()
    val listeners = mutableListOf<Subscription<EventSink>>()
    val interceptors = PluginInterceptors()
    val cleanup = mutableListOf<() -> Unit>()

    fun dispose() {
        interceptors.clear()
        listeners.clear()
        tools.clear()
        commands.clear()
        routers.clear()
        for (action in cleanup.asReversed()) action()
        cleanup.clear()
    }
}

/** A synchronous cleanup violation may gain a more specific diagnosis after release. */
internal class PendingReleaseFailure(message: String) : IllegalStateException(message) {
    var onRejection: ((String) -> Unit)? = null
}

internal class PluginLoader(
    private val binding: ExecutionBinding,
    grants: List<PluginGrant>,
    private val reserved: Set<String>,
    private val virtual: ModelKey?,
    private val lastError: MutableStateFlow<String?>
) {
    private val delayedError = MutableStateFlow<PendingReleaseFailure?>(null)

    private fun report(message: String, failure: Throwable? = null) {
        val pending = failure as? PendingReleaseFailure
        delayedError.value = pending
        lastError.value = message
        pending?.onRejection = { detail ->
            if (delayedError.compareAndSet(pending, null)) {
                lastError.compareAndSet(message, "$message: $detail")
            }
        }
    }

    private val policy = grants.associate {
        it.id to PluginGrant(it.id, it.tools, it.observeEvents, it.interceptTools, it.commands, it.virtualModels)
    }

    init { require(policy.size == grants.size) { "Duplicate plugin grant" } }

    private fun ordered(plugins: List<HostPlugin>): List<HostPlugin> {
        val ids = mutableSetOf<String>()
        val providers = mutableMapOf<String, HostPlugin>()
        for (plugin in plugins) {
            require(plugin.id in policy) { "Plugin not granted: ${plugin.id}" }
            require(ids.add(plugin.id)) { "Duplicate plugin: ${plugin.id}" }
            for (key in plugin.provides) {
                require(providers.put(key.name, plugin) == null) { "Duplicate provider: ${key.name}" }
            }
        }
        val visiting = mutableSetOf<HostPlugin>()
        val ready = linkedSetOf<HostPlugin>()
        fun visit(plugin: HostPlugin) {
            if (plugin in ready) return
            require(visiting.add(plugin)) { "Cyclic dependency at ${plugin.id}" }
            for (key in plugin.requires) {
                val provider = providers[key.name]
                require(provider != null && key in provider.provides) { "${plugin.id} requires ${key.name}" }
                visit(provider)
            }
            visiting.remove(plugin)
            ready.add(plugin)
        }
        plugins.forEach(::visit)
        return ready.toList()
    }

    suspend fun prepare(sources: List<PluginSource>): PluginSet {
        // Validate the entire plan before the first import or class initializer can run.
        val planned = sources.toList()
        val ids = mutableSetOf<String>()
        val formats = supportedPluginFormats()
        for (source in planned) {
            require(source.id in policy) { "Plugin not granted: ${source.id}" }
            require(ids.add(source.id)) { "Duplicate plugin: ${source.id}" }
            require(source.format in formats) { "Unsupported plugin format: ${source.format}" }
        }
        val staged = PluginSet()
        val services = mutableMapOf<ServiceKey<*>, Any>()
        val names = reserved.toMutableSet()
        val commandNames = mutableSetOf<String>()
        val virtualNames = mutableSetOf<ModelKey>()
        try {
            val plugins = planned.map { source ->
                currentCoroutineContext().ensureActive()
                val loaded = source.open(binding)
                // Take ownership immediately. Even a bad identity or an invalid graph must release its sources.
                staged.cleanup.add {
                    try { loaded.release() } catch (failure: Throwable) {
                        report("${source.id} release: ${failure.message}", failure)
                    }
                }
                currentCoroutineContext().ensureActive()
                require(loaded.plugin.id == source.id) { "Plugin identity mismatch: ${source.id}" }
                staged.descriptors.add(PluginDescriptor(source.id, loaded.plugin.version, source.format))
                loaded.plugin
            }
            for (plugin in ordered(plugins)) {
                currentCoroutineContext().ensureActive()
                val grant = policy.getValue(plugin.id)
                val scope = object : SubscriptionScope {
                    override val binding = this@PluginLoader.binding
                    var installing = true

                    @Suppress("UNCHECKED_CAST")
                    override fun <T : Any> service(key: ServiceKey<T>): T {
                        check(installing)
                        require(key in plugin.requires) { "Undeclared dependency: ${key.name}" }
                        return services.getValue(key) as T
                    }

                    override fun <T : Any> provide(key: ServiceKey<T>, value: T) {
                        check(installing)
                        require(key in plugin.provides && key !in services) { "Invalid provider: ${key.name}" }
                        services[key] = value
                    }

                    override fun tool(tool: AgentTool, effect: Effect) {
                        check(installing)
                        require(grant.tools[tool.name] == effect) { "Tool not granted: ${plugin.id}/${tool.name} ($effect)" }
                        require(names.add(tool.name)) { "Duplicate tool registration: ${tool.name}" }
                        staged.tools.add(Registration(tool, effect, "${plugin.id}@${plugin.version}"))
                    }

                    override fun command(
                        name: String, description: String, handler: suspend (PluginCommandCall) -> String
                    ) {
                        check(installing)
                        requirePluginCommandName(name)
                        require(name in grant.commands) { "Command not granted: ${plugin.id}/$name" }
                        require(commandNames.add(name)) { "Duplicate command registration: $name" }
                        val descriptor = PluginCommandDescriptor(name, description, plugin.id, plugin.version)
                        staged.commandDescriptors.add(descriptor)
                        staged.commands.add(PluginCommand(descriptor, handler))
                    }

                    override fun virtualModel(
                        key: ModelKey, route: suspend (PluginRouteCall) -> PluginRouteChoice
                    ) {
                        check(installing)
                        require(virtual != null) { "Virtual models are not enabled" }
                        require(key in grant.virtualModels) {
                            "Virtual model not granted: ${plugin.id}/${key.provider}/${key.id}"
                        }
                        require(key.provider == virtual.provider && key.id == virtual.id && key.type == "chat") {
                            "Virtual model is not the host selection: ${key.provider}/${key.id}"
                        }
                        require(virtualNames.add(ModelKey(key.provider, key.id))) {
                            "Duplicate virtual model registration: ${key.provider}/${key.id}"
                        }
                        staged.routers[ModelKey(key.provider, key.id)] = route
                    }

                    override fun beforeToolCall(enabled: () -> Boolean, handler: suspend (PluginToolCall) -> BeforeTool?) {
                        check(installing)
                        require(grant.interceptTools.isNotEmpty()) { "Tool interception not granted: ${plugin.id}" }
                        staged.interceptors.before.add(Subscription(enabled) { event ->
                            if (event.toolName !in grant.interceptTools) null else try {
                                handler(event)
                            } catch (failure: Exception) {
                                currentCoroutineContext().ensureActive()
                                report("${plugin.id} tool_call: ${failure.message}")
                                throw failure
                            }
                        })
                    }

                    override fun afterToolCall(enabled: () -> Boolean, handler: suspend (PluginToolResult) -> JsonObject?) {
                        check(installing)
                        require(grant.interceptTools.isNotEmpty()) { "Tool interception not granted: ${plugin.id}" }
                        staged.interceptors.after.add(Subscription(enabled) { event ->
                            if (event.call.toolName !in grant.interceptTools) null else try {
                                handler(event)?.checkedOverride()
                            } catch (failure: Exception) {
                                currentCoroutineContext().ensureActive()
                                report("${plugin.id} tool_result: ${failure.message}")
                                null
                            }
                        })
                    }

                    override fun subscribe(enabled: () -> Boolean, listener: EventSink) {
                        check(installing)
                        require(grant.observeEvents) { "Event access not granted: ${plugin.id}" }
                        staged.listeners.add(Subscription(enabled) { event ->
                            try {
                                listener(event)
                            } catch (failure: Exception) {
                                currentCoroutineContext().ensureActive()
                                report("${plugin.id} listener: ${failure.message}")
                            }
                        })
                    }

                    override fun onDispose(action: () -> Unit) {
                        check(installing)
                        staged.cleanup.add {
                            try { action() } catch (failure: Throwable) {
                                report("${plugin.id} cleanup: ${failure.message}")
                            }
                        }
                    }
                }
                try {
                    plugin.install(scope)
                    for (key in plugin.provides) {
                        require(key in services) { "${plugin.id} did not provide ${key.name}" }
                    }
                } finally {
                    scope.installing = false
                }
            }
            return staged
        } catch (failure: Throwable) {
            staged.dispose()
            throw failure
        }
    }
}

/** Dynamic registrations can be revoked. Bundled callbacks remain live for the whole installation. */
internal interface SubscriptionScope : PluginScope {
    fun beforeToolCall(enabled: () -> Boolean, handler: suspend (PluginToolCall) -> BeforeTool?)
    fun afterToolCall(enabled: () -> Boolean, handler: suspend (PluginToolResult) -> JsonObject?)
    fun subscribe(enabled: () -> Boolean, listener: EventSink)

    override fun beforeToolCall(handler: suspend (PluginToolCall) -> BeforeTool?) = beforeToolCall({ true }, handler)
    override fun afterToolCall(handler: suspend (PluginToolResult) -> JsonObject?) = afterToolCall({ true }, handler)
    override fun subscribe(listener: EventSink) = subscribe({ true }, listener)
}

internal class Subscription<T>(val enabled: () -> Boolean, val callback: T)

internal fun <T> List<Subscription<T>>.liveSnapshot(): List<T> =
    filter { it.enabled() }.map { it.callback }
