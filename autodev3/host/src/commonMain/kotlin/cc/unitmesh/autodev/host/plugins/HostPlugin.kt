package cc.unitmesh.autodev.host.plugins

import cc.unitmesh.autodev.agent.AgentTool
import cc.unitmesh.autodev.agent.EventSink
import cc.unitmesh.autodev.host.Effect
import cc.unitmesh.autodev.host.ExecutionBinding
import cc.unitmesh.autodev.host.Registration
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Ports and their consumers share this token. A matching string alone cannot forge a typed service. */
class ServiceKey<T : Any>(val name: String) {
    init { require(name.isNotBlank()) }
}

/** Host policy for trusted in-process code, fixed for the lifetime of one ExecutionHost. */
class PluginGrant(val id: String, tools: Map<String, Effect> = emptyMap(), val observeEvents: Boolean = false) {
    val tools = tools.toMap()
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
    fun subscribe(listener: EventSink)
    fun onDispose(action: () -> Unit)
}

/** Unloads the whole dependency graph it installed. Stale handles cannot unload a replacement. */
class PluginHandle internal constructor(private val unload: suspend () -> Boolean) {
    suspend fun dispose(): Boolean = unload()
}

internal class PluginSet {
    val token = Any()
    val tools = mutableListOf<Registration>()
    val listeners = mutableListOf<EventSink>()
    val cleanup = mutableListOf<() -> Unit>()

    fun dispose() {
        listeners.clear()
        tools.clear()
        for (action in cleanup.asReversed()) action()
        cleanup.clear()
    }
}

internal class PluginLoader(
    private val binding: ExecutionBinding,
    grants: List<PluginGrant>,
    private val reserved: Set<String>,
    private val report: (String) -> Unit
) {
    private val policy = grants.associate { it.id to PluginGrant(it.id, it.tools, it.observeEvents) }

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

    fun prepare(plugins: List<HostPlugin>): PluginSet {
        val staged = PluginSet()
        val services = mutableMapOf<ServiceKey<*>, Any>()
        val names = reserved.toMutableSet()
        try {
            for (plugin in ordered(plugins)) {
                val grant = policy.getValue(plugin.id)
                val scope = object : PluginScope {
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

                    override fun subscribe(listener: EventSink) {
                        check(installing)
                        require(grant.observeEvents) { "Event access not granted: ${plugin.id}" }
                        staged.listeners.add { event ->
                            try {
                                listener(event)
                            } catch (failure: Exception) {
                                currentCoroutineContext().ensureActive()
                                report("${plugin.id} listener: ${failure.message}")
                            }
                        }
                    }

                    override fun onDispose(action: () -> Unit) {
                        check(installing)
                        staged.cleanup.add {
                            try { action() } catch (failure: Exception) {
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
