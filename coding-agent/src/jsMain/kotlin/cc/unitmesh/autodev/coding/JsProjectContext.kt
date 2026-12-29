@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.coding.resources.ProjectContext
import cc.unitmesh.autodev.coding.resources.ProjectContextFile
import cc.unitmesh.autodev.coding.resources.ProjectContextFs
import cc.unitmesh.autodev.coding.resources.ProjectContextPaths
import cc.unitmesh.autodev.coding.resources.ProjectContextStat
import cc.unitmesh.autodev.coding.resources.PromptSourceOptions
import kotlin.js.json

@JsExport
fun jsLoadProjectContextFiles(options: dynamic, host: dynamic): Array<dynamic> {
    val loader = projectContext(host)
    val cwd = requiredString(options?.cwd, "cwd")
    val agentDir = requiredString(options?.agentDir, "agentDir")
    return loader.loadProjectContextFiles(cwd, agentDir).map(::fileToJs).toTypedArray()
}

@JsExport
fun jsLoadPromptSources(options: dynamic, host: dynamic): dynamic {
    val loader = projectContext(host)
    val result = loader.loadPromptSources(
        PromptSourceOptions(
            cwd = requiredString(options?.cwd, "cwd"),
            agentDir = requiredString(options?.agentDir, "agentDir"),
            projectTrusted = options?.projectTrusted == true,
            readProjectContext = (options?.readProjectContext as? Boolean) ?: (options?.projectTrusted == true),
            noContextFiles = options?.noContextFiles == true,
            systemPrompt = optionalString(options?.systemPrompt),
            appendSystemPrompt = optionalStringList(options?.appendSystemPrompt),
            agentsFilesOverride = jsAgentsOverride(options?.agentsFilesOverride),
            systemPromptOverride = jsSystemOverride(options?.systemPromptOverride),
            appendSystemPromptOverride = jsAppendOverride(options?.appendSystemPromptOverride),
        ),
    )
    return json(
        "agentsFiles" to json("agentsFiles" to result.agentsFiles.map(::fileToJs).toTypedArray()),
        "systemPrompt" to (result.systemPrompt ?: undefined),
        "systemPromptSource" to (result.systemPromptSource?.let { json("path" to it.path) } ?: undefined),
        "appendSystemPrompt" to result.appendSystemPrompt.toTypedArray(),
        "appendSystemPromptSources" to result.appendSystemPromptSources.map { json("path" to it.path) }.toTypedArray(),
    )
}

private fun projectContext(host: dynamic): ProjectContext {
    check(host != null && jsTypeOf(host) != "undefined") { "ProjectContext host is required" }
    check(host.fs != null && jsTypeOf(host.fs) != "undefined") { "ProjectContext host.fs is required" }
    check(host.path != null && jsTypeOf(host.path) != "undefined") { "ProjectContext host.path is required" }
    check(host.platform is String) { "ProjectContext host.platform is required" }
    for (name in listOf("existsSync", "readFileSync", "realpathSync", "statSync", "lstatSync")) {
        check(jsTypeOf(host.fs[name]) == "function") { "ProjectContext host.fs.$name is required" }
    }
    return ProjectContext(NodeProjectFs(host.fs), NodeProjectPaths(host.path, host.platform as String))
}

private fun fileToJs(file: ProjectContextFile): dynamic = json("path" to file.path, "content" to file.content)

private fun requiredString(value: dynamic, name: String): String {
    check(value is String && value != "") { "ProjectContext options.$name is required" }
    return value
}

private fun optionalString(value: dynamic): String? =
    if (value == null || jsTypeOf(value) == "undefined") null else value as String

private fun optionalStringList(value: dynamic): List<String>? {
    if (value == null || jsTypeOf(value) == "undefined") return null
    val size = (value.length as Number).toInt()
    return List(size) { index -> value[index] as String }
}

private fun jsAgentsOverride(fn: dynamic): ((List<ProjectContextFile>) -> List<ProjectContextFile>)? {
    if (fn == null || jsTypeOf(fn) != "function") return null
    return { base ->
        val input = json("agentsFiles" to base.map(::fileToJs).toTypedArray())
        val output = fn(input)
        val files = output?.agentsFiles ?: output
        val size = (files.length as Number).toInt()
        List(size) { index ->
            val item = files[index]
            ProjectContextFile(item.path as String, item.content as String)
        }
    }
}

private fun jsSystemOverride(fn: dynamic): ((String?) -> String?)? {
    if (fn == null || jsTypeOf(fn) != "function") return null
    return { base ->
        val output = fn(base ?: undefined)
        if (output == null || jsTypeOf(output) == "undefined") null else output as String
    }
}

private fun jsAppendOverride(fn: dynamic): ((List<String>) -> List<String>)? {
    if (fn == null || jsTypeOf(fn) != "function") return null
    return { base ->
        val output = fn(base.toTypedArray())
        val size = (output.length as Number).toInt()
        List(size) { index -> output[index] as String }
    }
}

internal class NodeProjectFs(private val fs: dynamic) : ProjectContextFs {
    private inline fun <T> io(action: () -> T): T = try {
        action()
    } catch (e: dynamic) {
        throw IllegalStateException(e.message as? String ?: "ProjectContext I/O failed")
    }

    override fun exists(path: String): Boolean = io { fs.existsSync(path) as Boolean }

    override fun read(path: String): String = io { fs.readFileSync(path, "utf8") as String }

    override fun realpath(path: String): String = io { fs.realpathSync(path) as String }

    override fun stat(path: String): ProjectContextStat? = io {
        val stat = fs.statSync(path)
        ProjectContextStat(stat.isFile() as Boolean, stat.isDirectory() as Boolean)
    }

    override fun lstat(path: String): ProjectContextStat? = io {
        val stat = fs.lstatSync(path)
        ProjectContextStat(stat.isFile() as Boolean, stat.isDirectory() as Boolean)
    }
}

internal class NodeProjectPaths(private val path: dynamic, platform: String) : ProjectContextPaths {
    override val separator: Char = (path.sep as String).single()
    override val windows: Boolean = platform == "win32"
    override fun isAbsolute(value: String): Boolean = path.isAbsolute(value) as Boolean
    override fun join(base: String, name: String): String = path.join(base, name) as String
    override fun dirname(value: String): String = path.dirname(value) as String
    override fun basename(value: String): String = path.basename(value) as String
    override fun resolve(value: String): String = path.resolve(value) as String
    override fun resolve(base: String, value: String): String = path.resolve(base, value) as String
}
