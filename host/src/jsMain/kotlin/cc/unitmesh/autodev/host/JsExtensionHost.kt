@file:OptIn(ExperimentalJsExport::class, kotlin.uuid.ExperimentalUuidApi::class)

package cc.unitmesh.autodev.host

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.ai.provider.ModelStreams
import cc.unitmesh.autodev.coding.models.ModelKey
import cc.unitmesh.autodev.coding.session.SessionManager
import cc.unitmesh.autodev.coding.isVirtualModel
import cc.unitmesh.autodev.host.plugins.*
import kotlinx.serialization.json.*
import kotlin.js.Promise
import kotlin.js.json
import kotlin.uuid.Uuid

private fun grants(values: dynamic): List<PluginGrant> {
    if (values == null) return emptyList()
    require(js("Array").isArray(values) === true) { "Expected plugin grants array" }
    return List(values.length as Int) { index ->
        val spec = values[index]
        val tools = if (spec.tools == null) emptyMap() else asObject(spec.tools).mapValues {
            effect(it.value.jsonPrimitive.content)
        }
        val intercept = spec.interceptTools
        require(intercept == null || js("Array").isArray(intercept) == true) { "Expected interceptTools array" }
        val names = if (intercept == null) emptyList() else List(intercept.length as Int) { part ->
            requireNotNull(intercept[part] as? String) { "Expected a tool name" }
        }
        require(names.distinct().size == names.size) { "Duplicate tool interception grant" }
        val granted = spec.commands
        require(granted == null || js("Array").isArray(granted) == true) { "Expected commands array" }
        val commands = if (granted == null) emptyList() else List(granted.length as Int) { part ->
            requireNotNull(granted[part] as? String) { "Expected a command name" }
        }
        require(commands.none { it.isBlank() }) { "Invalid command name" }
        require(commands.distinct().size == commands.size) { "Duplicate command grant" }
        val listed = spec.virtualModels
        require(listed == null || js("Array").isArray(listed) == true) { "Expected virtualModels array" }
        val keys = if (listed == null) emptyList() else List(listed.length as Int) { part ->
            val entry = listed[part]
            val provider = entry?.provider as? String
            val id = entry?.id as? String
            require(!provider.isNullOrBlank() && !id.isNullOrBlank()) { "Invalid virtual model grant" }
            ModelKey(provider, id)
        }
        require(keys.distinct().size == keys.size) { "Duplicate virtual model grant" }
        PluginGrant(
            spec.id as String, tools, flag(spec.observeEvents, "observeEvents"), names.toSet(),
            commands = commands.toSet(), virtualModels = keys.toSet()
        )
    }
}

private fun modelTargets(bridge: JsValues, values: dynamic): List<HostModelTarget> {
    if (values == null) return emptyList()
    require(js("Array").isArray(values) === true) { "Expected modelTargets array" }
    return List(values.length as Int) { index ->
        val spec = values[index]
        require(spec != null && jsTypeOf(spec) == "object") { "Expected a model target" }
        require(spec.model != null) { "Expected a target model" }
        require(jsTypeOf(spec.streamFn) == "function") { "Expected a target stream function" }
        // Each physical target keeps its own stream, credentials and options.
        val stream = bridge.modelStream(
            json(
                "getApiKey" to spec.getApiKey,
                "identity" to json("client" to "autodev3", "attribution" to null)
            ),
            spec.streamFn
        )
        HostModelTarget(
            bridge.model(spec.model), stream,
            if (spec.modelOptions == null) JsonObject(emptyMap()) else asObject(spec.modelOptions)
        )
    }
}

private fun builtInStream(model: Model, getApiKey: dynamic): ModelStream {
    val stream = ModelStreams.builtIn().boundTo(model)
    if (getApiKey == null) return stream
    require(jsTypeOf(getApiKey) == "function") { "Expected a credential resolver" }
    return ModelStream { request, emit ->
        val key = request.signal.awaitCallback { resolve(callJs { getApiKey(model.provider) }) as? String }
        val fields = request.options.toMutableMap()
        fields.remove("apiKey")
        if (!key.isNullOrEmpty()) fields["apiKey"] = JsonPrimitive(key)
        stream.stream(request.copy(options = JsonObject(fields)), emit)
    }
}

private fun authorizer(callback: dynamic) = Authorizer { op ->
    val result = if (callback == null) op.effect == Effect.READ else resolve(callJs {
        callback(json(
            "binding" to op.binding.view(), "attemptId" to op.key.attemptId, "callId" to op.key.callId,
            "toolName" to op.toolName, "version" to op.version, "effect" to op.effect.name.lowercase(),
            "arguments" to asJs(op.arguments),
        ))
    })
    if (result === true) Permission.Allow else Permission.Deny("Permission denied")
}

/** One in-memory host per caller. The JS facade supplies a trusted importer or a bundled factory. */
@JsExport
class JsExtensionHost(options: dynamic) {
    private val binding = ExecutionBinding(
        options.principal as String, options.sessionId as? String ?: Uuid.generateV7().toString(),
        options.target as String, options.cwd as String
    )
    private var controller: dynamic = null
    private val bridge = JsValues { controller?.signal }
    private val model = bridge.model(options.model)
    private val runtime = ExecutionHost(
        binding, SessionManager.inMemory(binding.workspace, binding.sessionId), model,
        if (isVirtualModel(model)) null
        else if (options.streamFn == null) builtInStream(model, options.getApiKey)
        else bridge.modelStream(json("getApiKey" to options.getApiKey,
            "identity" to (options.identity ?: json("client" to "autodev3", "attribution" to null))), options.streamFn),
        registrations = emptyList(), authorizer = authorizer(options.authorize),
        options = if (options.modelOptions == null) JsonObject(emptyMap()) else asObject(options.modelOptions),
        systemPrompt = options.systemPrompt as? String, pluginGrants = grants(options.pluginGrants),
        modelTargets = modelTargets(bridge, options.modelTargets)
    )

    val sessionId get() = binding.sessionId
    val lastPluginError get() = runtime.lastPluginError.value
    val attemptId get() = runtime.attempts.value?.id
    val plugins: dynamic get() = runtime.plugins.map { plugin ->
        json("id" to plugin.id, "version" to plugin.version, "format" to plugin.format.name.lowercase())
    }.toTypedArray()
    val tools: dynamic get() = runtime.state.tools.map { asJs(it.declaration.toJson()) }.toTypedArray()
    val commands: dynamic get() = js("Object").freeze(runtime.commands.map { command ->
        js("Object").freeze(json(
            "name" to command.name, "description" to command.description,
            "pluginId" to command.pluginId, "version" to command.version
        ))
    }.toTypedArray())

    fun reload(specs: Array<dynamic>): Promise<dynamic> = startPromise {
        val handle = runtime.reloadSources(specs.map { bridge.pluginSource(it) { controller?.signal } })
        json("dispose" to { startPromise { handle.dispose() } })
    }

    fun subscribe(handler: dynamic): () -> Unit = runtime.subscribe { event, _ ->
        resolve(callJs { handler(asJs(event.toJson())) })
    }

    fun prompt(text: String): Promise<dynamic> = startPromise {
        check(controller == null) { "A prompt is already active" }
        controller = js("new AbortController()")
        try {
            val run = runtime.prompt(text)
            json("attemptId" to run.attempt.id, "aborted" to run.aborted,
                "messages" to run.messages.map { asJs(it.fields) }.toTypedArray())
        } finally {
            controller = null
        }
    }

    fun invokeCommand(name: String, args: String = ""): Promise<String> = startPromise {
        check(controller == null) { "A prompt is already active" }
        controller = js("new AbortController()")
        try {
            runtime.invokeCommand(name, args)
        } finally {
            controller = null
        }
    }

    fun stop(attemptId: String): Promise<Boolean> = startPromise {
        val owner = controller
        val stopped = runtime.stop(Attempt(binding.sessionId, attemptId))
        if (stopped) owner?.abort()
        stopped
    }

    fun steer(attemptId: String, text: String): Promise<Boolean> = startPromise {
        runtime.steer(Attempt(binding.sessionId, attemptId), text)
    }

    fun followUp(attemptId: String, text: String): Promise<Boolean> = startPromise {
        runtime.followUp(Attempt(binding.sessionId, attemptId), text)
    }

    fun close() = runtime.close()
}
