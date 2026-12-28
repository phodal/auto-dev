@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import kotlin.js.Promise
import kotlin.js.json

private fun missing(value: dynamic): Boolean = value == null || jsTypeOf(value) == "undefined"

private fun items(value: dynamic): List<dynamic> =
    if (missing(value) || value.length == null) emptyList() else List(value.length as Int) { value[it] }

private fun textOf(failure: dynamic): String {
    val message = failure?.message as? String
    if (!message.isNullOrEmpty()) return message
    if (failure is Throwable) return failure.message ?: "Service creation failed"
    return js("String")(failure) as String
}

private fun diagnostic(type: String, message: String): dynamic = json("type" to type, "message" to message)

private fun eachEntry(map: dynamic, visit: (String, dynamic) -> Unit) {
    if (missing(map) || jsTypeOf(map.forEach) != "function") return
    map.forEach { value: dynamic, key: dynamic -> visit(key as String, value) }
}

/** Drain each extension generation exactly once, before the host chooses an initial model. */
@JsExport
fun jsApplyProviderRegistrations(runtime: dynamic, state: dynamic): Array<dynamic> {
    if (state == null) return emptyArray()
    bindRegistrationGeneration(runtime, state)
    val errors = mutableListOf<dynamic>()
    fun drain(name: String, register: (dynamic) -> Unit) {
        val pending = state[name] ?: return
        if (pending.length == 0) return
        state[name] = js("[]")
        for (item in items(pending)) {
            try {
                register(item)
            } catch (failure: dynamic) {
                errors.add(json("event" to "register_provider", "extensionPath" to item.extensionPath,
                    "error" to textOf(failure)))
            }
        }
    }
    drain("pendingProviderRegistrations") { leasedRegisterProvider(runtime, state, it.name, it.config) }
    drain("pendingNativeProviderRegistrations") { leasedRegisterNativeProvider(runtime, state, it.provider) }
    drain("pendingVirtualModelRegistrations") { leasedRegisterVirtualModel(runtime, state, it.definition) }
    return errors.toTypedArray()
}

/** Host constructors stay in JS. This class owns cwd binding, injection, diagnostics and cleanup. */
@JsExport
class JsSessionServices(private val host: dynamic) {
    fun create(options: dynamic): Promise<dynamic> = startPromise { assemble(options ?: json()) }

    private suspend fun assemble(options: dynamic): dynamic {
        require(jsTypeOf(host?.resolvePath) == "function") { "Host must supply resolvePath" }
        val cwd = host.resolvePath(options.cwd as? String ?: ".") as String
        val owned = Owned()
        try {
            val agentDir = resolveAgentDir(options, cwd)
            val modelRuntime = bindRuntime(options, owned)
            val settingsManager = bindSettings(options, cwd, agentDir, owned)
            // Resource discovery reads settings, so refresh them before the first loader pass.
            if (settingsManager?.reload != null) resolve(settingsManager.reload())
            val resourceLoader = bindLoader(options, cwd, agentDir, settingsManager, owned)
            // Created loaders already reload once. Only an injected loader needs an extra pass.
            if (!missing(options.resourceLoader) && options.resourceLoaderReloadOptions != null &&
                resourceLoader?.reload != null
            ) {
                resolve(resourceLoader.reload(options.resourceLoaderReloadOptions))
            }
            val diagnostics = mutableListOf<dynamic>()
            applyPending(modelRuntime, resourceLoader, diagnostics)
            if (modelRuntime?.refresh != null) resolve(modelRuntime.refresh(json("allowNetwork" to false)))
            val modelsError = if (modelRuntime?.getError == null) null else modelRuntime.getError() as? String
            if (!modelsError.isNullOrEmpty()) {
                diagnostics.add(diagnostic("warning", "models.json error: $modelsError"))
            }
            diagnostics.addAll(applyFlags(resourceLoader, options.extensionFlagValues))
            return json(
                "cwd" to cwd,
                "agentDir" to agentDir,
                "modelRuntime" to modelRuntime,
                "settingsManager" to settingsManager,
                "resourceLoader" to resourceLoader,
                "diagnostics" to diagnostics.toTypedArray(),
            )
        } catch (failure: Throwable) {
            owned.release()
            throw failure
        } catch (failure: dynamic) {
            owned.release()
            throw failure
        }
    }

    private fun resolveAgentDir(options: dynamic, cwd: String): String {
        val given = options.agentDir as? String
        // Do not fall back to a home agent directory.
        return if (given.isNullOrEmpty()) cwd else host.resolvePath(given) as String
    }

    private suspend fun bindRuntime(options: dynamic, owned: Owned): dynamic {
        // Injected runtimes stay caller-owned. Extra create options are ignored.
        if (!missing(options.modelRuntime)) return options.modelRuntime
        require(jsTypeOf(host.createModelRuntime) == "function") { "Host must supply createModelRuntime" }
        rejectUnsupportedRuntimeOptions(options)
        val signal = runtimeSignal(options)
        signal?.throwIfAborted?.call(signal)
        val created = resolve(host.createModelRuntime(runtimeCreateOptions(options, signal)))
        owned.runtime = created
        return created
    }

    private fun runtimeSignal(options: dynamic): dynamic {
        // Keep Pi service naming, and still accept the ModelRuntime signal name.
        if (!missing(options.modelRuntimeSignal)) return options.modelRuntimeSignal
        if (!missing(options.signal)) return options.signal
        return undefined
    }

    private fun rejectUnsupportedRuntimeOptions(options: dynamic) {
        require(!present(options, "authPath")) { "Disk credential storage is not supported" }
        requireModelsStoreRoute(options)
        require(!present(options, "catalogBaseUrl")) { "Remote catalog lookup is not supported" }
        require(options.allowModelNetwork != true) { "Network model discovery is not supported" }
    }

    private fun runtimeCreateOptions(options: dynamic, signal: dynamic): dynamic {
        // Forward only host-supplied injections. Do not join agentDir or project files.
        val created: dynamic = json(
            "modelsPath" to jsCatalogPath(options.modelsPath),
            "allowModelNetwork" to false,
            "streamFn" to (options.streamFn ?: undefined),
            "signal" to (signal ?: undefined),
        )
        if (present(options, "credentials")) created.credentials = options.credentials
        if (present(options, "configValues")) created.configValues = options.configValues
        if (present(options, "modelsStore")) created.modelsStore = options.modelsStore
        if (present(options, "modelsStorePath")) created.modelsStorePath = options.modelsStorePath
        if (jsTypeOf(options.openModelsStore) == "function") created.openModelsStore = options.openModelsStore
        if (present(options, "apiProviders")) created.apiProviders = options.apiProviders
        return created
    }

    private fun requireModelsStoreRoute(options: dynamic) {
        if (!present(options, "modelsStorePath") || present(options, "modelsStore")) return
        require(jsTypeOf(options.openModelsStore) == "function") { "Disk model store is not supported" }
    }

    private fun present(options: dynamic, name: String): Boolean = !missing(options[name])

    private fun bindSettings(options: dynamic, cwd: String, agentDir: String, owned: Owned): dynamic {
        if (!missing(options.settingsManager)) return options.settingsManager
        if (!missing(options.agentDir) && jsTypeOf(host.createSettingsManager) == "function") {
            val created = host.createSettingsManager(cwd, agentDir)
            owned.settings = created
            return created
        }
        require(jsTypeOf(host.createMemorySettings) == "function") { "Host must supply createMemorySettings" }
        val created = host.createMemorySettings(json())
        owned.settings = created
        return created
    }

    private suspend fun bindLoader(
        options: dynamic,
        cwd: String,
        agentDir: String,
        settingsManager: dynamic,
        owned: Owned,
    ): dynamic {
        if (!missing(options.resourceLoader)) return options.resourceLoader
        require(jsTypeOf(host.createResourceLoader) == "function") { "Host must supply createResourceLoader" }
        require(jsTypeOf(host.loadSkills) == "function") { "Host must supply loadSkills" }
        require(jsTypeOf(host.loadPromptTemplates) == "function") { "Host must supply loadPromptTemplates" }
        val loaderOptions = options.resourceLoaderOptions ?: json()
        val disabled = loaderOptions.noExtensions == true
        val resources = JsSessionResourceLoader(json(
            "cwd" to cwd,
            "agentDir" to agentDir,
            "settingsManager" to settingsManager,
            "noSkills" to (loaderOptions.noSkills == true),
            "noPromptTemplates" to (loaderOptions.noPromptTemplates == true),
            "skillsOverride" to loaderOptions.skillsOverride,
            "promptsOverride" to loaderOptions.promptsOverride,
            "additionalSkillPaths" to items(loaderOptions.additionalSkillPaths).toTypedArray(),
            "additionalPromptTemplatePaths" to items(loaderOptions.additionalPromptTemplatePaths).toTypedArray(),
        ), host)
        val created = resolve(host.createResourceLoader(json(
            "cwd" to cwd,
            "agentDir" to agentDir,
            "settingsManager" to settingsManager,
            "eventBus" to (loaderOptions.eventBus ?: undefined),
            "execCommand" to (loaderOptions.execCommand ?: options.execCommand ?: undefined),
            "resourceLoader" to resources,
            "extensionFactories" to if (disabled) emptyArray<dynamic>() else factories(loaderOptions),
            "paths" to if (disabled) emptyArray<String>() else explicitPaths(loaderOptions),
        )))
        owned.loader = created
        return created
    }

    private fun factories(options: dynamic): Array<dynamic> {
        val listed = mutableListOf<dynamic>()
        listed.addAll(items(options.extensionFactories))
        listed.addAll(items(options.factories))
        return listed.toTypedArray()
    }

    private fun explicitPaths(options: dynamic): Array<String> {
        val listed = mutableListOf<String>()
        for (path in items(options.additionalExtensionPaths) + items(options.paths)) {
            val value = path as? String ?: continue
            if (value.isNotEmpty()) listed.add(value)
        }
        return listed.toTypedArray()
    }

    private fun applyPending(runtime: dynamic, loader: dynamic, diagnostics: MutableList<dynamic>) {
        val extensions = if (loader?.getExtensions == null) null else loader.getExtensions()
        for (failure in jsApplyProviderRegistrations(runtime, extensions?.runtime)) {
            diagnostics.add(diagnostic("error", "Extension \"${failure.extensionPath}\" error: ${failure.error}"))
        }
    }

    private fun applyFlags(loader: dynamic, values: dynamic): List<dynamic> {
        if (missing(values)) return emptyList()
        val registered = linkedMapOf<String, String>()
        val extensions = if (loader?.getExtensions == null) null else loader.getExtensions()
        for (extension in items(extensions?.extensions)) {
            eachEntry(extension.flags) { name, flag ->
                val type = flag?.type as? String
                if (type != null) registered[name] = type
            }
        }
        val diagnostics = mutableListOf<dynamic>()
        val unknown = mutableListOf<String>()
        val runtime = extensions?.runtime
        eachEntry(values) { name, value ->
            val type = registered[name]
            if (type == null) {
                unknown.add(name)
                return@eachEntry
            }
            if (type == "boolean") {
                runtime?.flagValues?.set(name, true)
                return@eachEntry
            }
            if (jsTypeOf(value) == "string") {
                runtime?.flagValues?.set(name, value)
                return@eachEntry
            }
            diagnostics.add(diagnostic("error", "Extension flag \"--$name\" requires a value"))
        }
        if (unknown.isNotEmpty()) {
            val label = if (unknown.size == 1) "option" else "options"
            diagnostics.add(diagnostic(
                "error",
                "Unknown $label: ${unknown.joinToString(", ") { "--$it" }}",
            ))
        }
        return diagnostics
    }

    private class Owned {
        var runtime: dynamic = null
        var settings: dynamic = null
        var loader: dynamic = null

        suspend fun release() {
            close(loader)
            close(runtime)
            loader = null
            runtime = null
            settings = null
        }

        private suspend fun close(value: dynamic) {
            try {
                when {
                    value?.dispose != null -> resolve(value.dispose())
                    value?.close != null -> resolve(value.close())
                }
            } catch (_: dynamic) {
                // Cleanup must not hide the original creation failure.
            }
        }
    }
}

@JsExport
fun jsCreateAgentSessionServices(options: dynamic, host: dynamic): Promise<dynamic> =
    JsSessionServices(host).create(options)
