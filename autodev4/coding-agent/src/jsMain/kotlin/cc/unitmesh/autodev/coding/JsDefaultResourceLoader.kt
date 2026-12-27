@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import kotlin.js.Promise
import kotlin.js.json

private fun records(value: dynamic): List<dynamic> =
    if (value == null) emptyList() else List(value.length as Int) { value[it] }

private class ResourceGeneration {
    val runtime = ExtensionRuntimeState()
    val loaders = mutableListOf<dynamic>()
    var result: dynamic = json(
        "extensions" to emptyArray<dynamic>(), "errors" to emptyArray<dynamic>(),
        "warnings" to emptyArray<dynamic>(), "runtime" to runtime.exported,
    )
    var sources: dynamic = null
    var assets: JsResourceAssets? = null

    suspend fun dispose() {
        runtime.releaseLeases = true
        runtime.invalidate()
        for (loader in loaders.asReversed()) resolve(loader.dispose())
        loaders.clear()
    }
}

/** Explicit local resource host. Loading a candidate cannot invalidate the last usable generation. */
@JsExport
class JsDefaultResourceLoader(private val options: dynamic, private val host: dynamic) {
    private val cwd = options.cwd as String
    private val settings = options.settingsManager
    private val factories = records(options.extensionFactories)
    private val builtins = factories.filter { it.builtin == true }.associateBy { it.name as String }
    private val inline = factories.filter { it.builtin != true }
    private val disabled = records(options.disabledBuiltinExtensions).map { it as String }.toSet()
    private val extra = options.additionalExtensionPaths ?: emptyArray<String>()
    private val resolver: dynamic
    private var active = ResourceGeneration()
    private var previewed: ResourceGeneration? = null
    private var loading = false
    private var closed = false
    private var loaded = false

    init {
        val request = js("Object").assign(json(), options, json("builtinExtensions" to builtins.keys.toTypedArray()))
        resolver = if (jsTypeOf(host.createPackageManager) == "function") host.createPackageManager(request) else {
            val local = JsLocalPackagePaths(request, host, installOnMissing = jsTypeOf(host.installPackage) == "function")
            json("resolve" to local::resolve, "resolveExtensionSources" to local::resolveExtensionSources)
        }
        if (jsTypeOf(resolver.setProgressCallback) == "function") resolver.setProgressCallback(options.onPackageProgress)
    }

    fun getExtensions(): dynamic = active.result
    fun getSkills(): dynamic = active.assets?.getSkills() ?: empty("skills")
    fun getPrompts(): dynamic = active.assets?.getPrompts() ?: empty("prompts")
    fun getThemes(): dynamic = active.assets?.getThemes() ?: empty("themes")
    fun getAgentsFiles(): dynamic = active.sources?.agentsFiles ?: json("agentsFiles" to emptyArray<dynamic>())
    fun getSystemPrompt(): dynamic = active.sources?.systemPrompt ?: undefined
    fun getSystemPromptSource(): dynamic = active.sources?.systemPromptSource ?: undefined
    fun getAppendSystemPrompt(): dynamic = active.sources?.appendSystemPrompt ?: emptyArray<String>()
    fun getAppendSystemPromptSources(): dynamic = active.sources?.appendSystemPromptSources ?: emptyArray<dynamic>()

    fun extendResources(paths: dynamic) {
        ensureOpen()
        checkNotNull(active.assets) { "Load resources before extending them" }.extendResources(paths)
    }

    fun loadProjectTrustExtensions(): Promise<dynamic> = startPromise {
        previewTrust()
    }

    fun reload(request: dynamic = undefined): Promise<dynamic> = startPromise {
        replace(request?.resolveProjectTrust)
        undefined
    }

    fun dispose(): Promise<dynamic> = startPromise {
        if (!closed) {
            closed = true
            releasePreview()
            active.dispose()
        }
        undefined
    }

    private fun ensureOpen() = check(!closed) { "Resource loader has been disposed" }

    private fun empty(key: String) = json(key to emptyArray<dynamic>(), "diagnostics" to emptyArray<dynamic>())

    private suspend fun releasePreview() {
        val current = previewed ?: return
        previewed = null
        current.dispose()
    }

    /** Preview untrusted extensions without replacing the last usable generation. */
    private suspend fun previewTrust(): dynamic {
        ensureOpen()
        check(!loading) { "A resource reload is already running" }
        loading = true
        val next = ResourceGeneration()
        try {
            // Match Pi: force untrusted settings and leave them untrusted after preview.
            settings.setProjectTrusted(false)
            collect(next, true, null)
            ensureOpen()
            val old = previewed
            previewed = next
            old?.dispose()
            return next.result
        } finally {
            loading = false
            if (previewed !== next) next.dispose()
        }
    }

    private suspend fun replace(decide: dynamic) {
        ensureOpen()
        check(!loading) { "A resource reload is already running" }
        loading = true
        val next = ResourceGeneration()
        try {
            if (loaded) host.clearCache()
            val before = if (jsTypeOf(decide) == "function") {
                settings.setProjectTrusted(false)
                collect(next, true, null)
                ensureOpen()
                val trusted = resolve(decide(json("extensionsResult" to next.result)))
                ensureOpen()
                settings.setProjectTrusted(trusted == true)
                next.result
            } else null
            collect(next, false, before)
            ensureOpen()
            val old = active
            active = next
            loaded = true
            old.dispose()
            releasePreview()
        } finally {
            loading = false
            if (active !== next) next.dispose()
        }
    }

    private suspend fun collect(next: ResourceGeneration, preview: Boolean, before: dynamic) {
        resolve(settings.reload())
        ensureOpen()
        val resolved = resolve(resolver.resolve())
        val cli = resolve(resolver.resolveExtensionSources(extra, json("temporary" to true)))
        ensureOpen()
        val paths = linkedMapOf<String, dynamic>()
        val sources = records(cli.extensions) + if (options.noExtensions == true) emptyList() else records(resolved.extensions)
        for (source in sources) {
            if (source.enabled != true) continue
            val path = source.path as String
            if (path.startsWith("builtin:") && (preview || path.removePrefix("builtin:") in disabled)) continue
            paths.getOrPut(key(path)) { source }
        }
        val warnings = resourceWarnings(resolved, cli, paths.values.map { it.path as String }.toTypedArray(), host)
        val previous = records(before?.extensions)
        val byPath = previous.filterNot { synthetic(it) }.associateBy { key(it.resolvedPath as String) }.toMutableMap()
        val errors = records(before?.errors).toMutableList()
        val failed = errors.map { key(it.path as String) }.toSet()
        val files = mutableListOf<String>()
        val newFactories = mutableListOf<dynamic>()
        for ((id, resource) in paths) {
            if (id in byPath || id in failed) continue
            val path = resource.path as String
            if (!path.startsWith("builtin:")) files.add(path) else {
                val builtin = builtins[path.removePrefix("builtin:")]
                if (builtin == null) errors.add(json("path" to path, "error" to "Unknown built-in extension: $path"))
                else newFactories.add(js("Object").assign(json(), builtin, json("path" to path, "hidden" to true)))
            }
        }
        val execCommand = options.execCommand ?: host.execCommand
        val result = resolve(host.loadFiles(files.toTypedArray(), cwd, json(
            "extensionFactories" to newFactories.toTypedArray(), "eventBus" to options.eventBus,
            "runtime" to next.runtime.exported, "agentDir" to options.agentDir, "execCommand" to execCommand,
        )))
        next.loaders.add(result)
        ensureOpen()
        errors.addAll(records(result.errors))
        for (extension in records(result.extensions)) byPath[key(extension.path as String)] = extension
        val ordered = mutableListOf<dynamic>()
        for ((id, resource) in paths) {
            val ext = byPath[id] ?: continue
            val info = ext.sourceInfo
            if (resource.metadata != null) js("Object").assign(info, resource.metadata)
            info.path = ext.path
            if (id.startsWith("builtin:")) info.source = "builtin"
            ordered.add(ext)
        }
        if (before != null) ordered.addAll(previous.filter(::synthetic))
        else if (inline.isNotEmpty()) {
            val loader = JsExtensionLoader(json(
                "cwd" to cwd, "extensionFactories" to inline.toTypedArray(),
                "eventBus" to options.eventBus, "runtime" to next.runtime.exported, "execCommand" to execCommand,
            ))
            next.loaders.add(loader)
            resolve(loader.reload())
            val loadedInline = loader.getExtensions()
            ordered.addAll(records(loadedInline.extensions))
            errors.addAll(records(loadedInline.errors))
        }
        val checked = checkExtensionConflicts(json(
            "extensions" to ordered.toTypedArray(), "errors" to errors.toTypedArray(),
            "warnings" to (records(before?.warnings) + warnings.toList()).toTypedArray(),
            "runtime" to next.runtime.exported,
        ))
        next.result = if (!preview && jsTypeOf(options.extensionsOverride) == "function") {
            options.extensionsOverride(checked)
        } else checked
        if (preview) return
        next.assets = JsResourceAssets(options, host).also { it.reload(resolved, cli) }
        val prompts = js("Object").assign(json(), options, json("projectTrusted" to settings.isProjectTrusted()))
        next.sources = jsLoadPromptSources(prompts, host)
    }

    private fun synthetic(extension: dynamic) = (extension.path as String).startsWith("<inline:")

    private fun key(path: String): String {
        if (path.startsWith("builtin:") || path.startsWith("<")) return path
        return host.getResourcePathKey(path) as String
    }
}
