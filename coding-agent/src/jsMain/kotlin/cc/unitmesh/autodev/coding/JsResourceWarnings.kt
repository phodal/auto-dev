package cc.unitmesh.autodev.coding

import kotlin.js.json

private const val APP_NAME = "pi"

private val HOST_PACKAGES = setOf(
    "@earendil-works/pi-agent-core",
    "@earendil-works/pi-ai",
    "@earendil-works/pi-coding-agent",
    "@earendil-works/pi-tui",
    "@mariozechner/pi-agent-core",
    "@mariozechner/pi-ai",
    "@mariozechner/pi-coding-agent",
    "@mariozechner/pi-tui",
    "@sinclair/typebox",
    "typebox",
)

private val RESOURCE_KINDS = arrayOf("extensions", "skills", "prompts", "themes")

private fun missing(value: dynamic): Boolean = value == null || jsTypeOf(value) == "undefined"

private fun items(value: dynamic): List<dynamic> {
    if (missing(value) || value.length == null) return emptyList()
    return List(value.length as Int) { value[it] }
}

private fun text(value: dynamic): String = if (missing(value)) "" else js("String")(value) as String

private fun stripBom(content: String): String =
    if (content.isNotEmpty() && content[0] == '\uFEFF') content.substring(1) else content

private fun installHint(failure: dynamic): String {
    val scope = text(failure.scope)
    if (scope == "temporary") return "Check the source and try again."
    val local = if (scope == "project") " --local" else ""
    return "Run \"$APP_NAME remove ${text(failure.source)}$local\" to remove it from settings.json."
}

private fun absorb(paths: dynamic, metadata: MutableMap<String, dynamic>) {
    if (missing(paths)) return
    for (kind in RESOURCE_KINDS) {
        for (resource in items(paths[kind])) {
            val path = resource?.path as? String ?: continue
            if (!metadata.containsKey(path)) metadata[path] = resource.metadata
        }
    }
}

private fun addWarning(
    warnings: MutableList<dynamic>,
    seen: MutableSet<String>,
    path: String,
    warning: String,
) {
    if (seen.add("$path\u0000$warning")) warnings.add(json("path" to path, "warning" to warning))
}

private fun collectInstall(paths: dynamic, warnings: MutableList<dynamic>, seen: MutableSet<String>) {
    if (missing(paths)) return
    for (failure in items(paths.installFailures)) {
        addWarning(
            warnings,
            seen,
            text(failure.source),
            "failed to install (${text(failure.message)}). ${installHint(failure)}",
        )
    }
}

private fun collectPackages(
    extensionPaths: Array<String>,
    metadata: Map<String, dynamic>,
    host: dynamic,
    warnings: MutableList<dynamic>,
    seen: MutableSet<String>,
) {
    val fs = host.fs
    val pathApi = host.path
    val roots = linkedSetOf<String>()
    for (extensionPath in extensionPaths) {
        val root = metadata[extensionPath]?.packageRoot as? String ?: continue
        if (root.isNotEmpty()) roots.add(root)
    }
    for (packageRoot in roots) {
        val manifestPath = pathApi.join(packageRoot, "package.json") as String
        if (fs.existsSync(manifestPath) != true) continue
        // Invalid JSON must keep native SyntaxError, matching Pi reload().
        val manifest = JSON.parse<dynamic>(stripBom(fs.readFileSync(manifestPath, "utf-8") as String))
        val dependencies = manifest.dependencies
        if (jsTypeOf(dependencies) != "object" || missing(dependencies) || js("Array").isArray(dependencies) == true) {
            continue
        }
        val hostDependencies = (js("Object").keys(dependencies).unsafeCast<Array<String>>())
            .filter { HOST_PACKAGES.contains(it) }
            .sorted()
        if (hostDependencies.isEmpty()) continue
        addWarning(
            warnings,
            seen,
            manifestPath,
            "Host-provided extension packages must be declared in peerDependencies with a \"*\" range, not dependencies: ${hostDependencies.joinToString(", ")}. Installed copies can bypass the extension loader and create duplicate runtime modules.",
        )
    }
}

/** Collect install and package-manifest warnings from ResolvedPaths. Host supplies fs and path. */
internal fun resourceWarnings(
    resolved: dynamic,
    cli: dynamic,
    extensionPaths: Array<String>,
    host: dynamic,
): Array<dynamic> {
    val warnings = mutableListOf<dynamic>()
    val seen = mutableSetOf<String>()
    collectInstall(resolved, warnings, seen)
    collectInstall(cli, warnings, seen)
    val metadata = linkedMapOf<String, dynamic>()
    absorb(resolved, metadata)
    absorb(cli, metadata)
    collectPackages(extensionPaths, metadata, host, warnings, seen)
    return warnings.toTypedArray()
}
