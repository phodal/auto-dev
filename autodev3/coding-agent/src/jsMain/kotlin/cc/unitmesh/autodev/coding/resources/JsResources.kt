@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.resources

import cc.unitmesh.autodev.coding.resources.ResourceSource.Kind
import kotlin.js.json

private class NodeSource(private val fs: dynamic, private val paths: dynamic) : ResourceSource {
    // Node throws native Error objects. Normalize them at the host boundary.
    private inline fun <T> io(action: () -> T): T = try {
        action()
    } catch (e: dynamic) {
        throw IllegalStateException(e.message as? String ?: "Resource I/O failed")
    }

    override val separator = (paths.sep as String).single()
    override fun resolve(base: String, path: String): String = paths.resolve(base, path)
    override fun key(path: String): String {
        val real = io { fs.realpathSync(path) as String }
        return if (separator == '\\') real.lowercase() else real
    }

    override fun kind(path: String): Kind? {
        val stat = io { fs.statSync(path, json("throwIfNoEntry" to false)) } ?: return null
        return when {
            stat.isFile() as Boolean -> Kind.FILE
            stat.isDirectory() as Boolean -> Kind.DIRECTORY
            else -> Kind.OTHER
        }
    }

    override fun list(directory: String) = io { fs.readdirSync(directory).unsafeCast<Array<String>>().toList() }
    override fun read(path: String): String = io { fs.readFileSync(path, "utf8") as String }
}

private fun loader(options: dynamic, host: dynamic) = ResourceLoader(
    NodeSource(host.fs, host.path),
    options.cwd as? String ?: ".",
    options.agentDir as? String,
    options.homeDir as? String ?: host.homeDir as String,
    options.configDir as? String ?: ".pi",
)

private fun strings(value: dynamic) = if (value == null) emptyList() else value.unsafeCast<Array<String>>().toList()

private fun SourceInfo.export() = json(
    "path" to path, "source" to source, "scope" to scope, "origin" to origin,
    "baseDir" to (baseDir ?: undefined),
).also { if (changelogPath != null) it["changelogPath"] = changelogPath }

@JsExport
fun jsCreateSyntheticSourceInfo(path: String, options: dynamic): dynamic = SourceInfo(
    path, options.source as String, options.scope as? String ?: "temporary",
    options.origin as? String ?: "top-level", options.baseDir as? String, options.changelogPath as? String,
).export()

private fun ResourceDiagnostic.export() = json("type" to type, "message" to message, "path" to path).also {
    if (collision != null) it["collision"] = json(
        "resourceType" to collision.resourceType, "name" to collision.name,
        "winnerPath" to collision.winnerPath, "loserPath" to collision.loserPath,
    )
}

private fun LoadSkillsResult.export() = json(
    "skills" to skills.map {
        json(
            "name" to it.name, "description" to it.description, "filePath" to it.filePath,
            "baseDir" to it.baseDir, "sourceInfo" to it.sourceInfo.export(),
            "disableModelInvocation" to it.disableModelInvocation,
        )
    }.toTypedArray(),
    "diagnostics" to diagnostics.map { it.export() }.toTypedArray(),
)

@JsExport
fun jsLoadSkillsFromDir(options: dynamic, host: dynamic): dynamic =
    loader(options, host).loadSkillsFromDir(options.dir, options.source as? String ?: "path").export()

@JsExport
fun jsLoadSkills(options: dynamic, host: dynamic): dynamic =
    loader(options, host).loadSkills(strings(options.skillPaths), options.includeDefaults as? Boolean ?: true).export()

@JsExport
fun jsLoadPromptTemplates(options: dynamic, host: dynamic): dynamic {
    val result = loader(options, host).loadPromptTemplates(
        strings(options.promptPaths), options.includeDefaults as? Boolean ?: true,
    )
    return json(
        "templates" to result.templates.map { t ->
            json(
                "name" to t.name, "description" to t.description, "content" to t.content,
                "filePath" to t.filePath, "sourceInfo" to t.sourceInfo.export(),
            ).also { if (t.argumentHint != null) it["argumentHint"] = t.argumentHint }
        }.toTypedArray(),
        "diagnostics" to result.diagnostics.map { it.export() }.toTypedArray(),
    )
}

@JsExport
fun jsFormatSkillsForPrompt(skills: dynamic, fileReadTool: String = "read"): String {
    val items = List(skills.length as Int) {
        val s = skills[it]
        Skill(s.name, s.description, s.filePath, s.baseDir, disableModelInvocation = s.disableModelInvocation == true)
    }
    return formatSkillsForPrompt(items, fileReadTool)
}

@JsExport fun jsParseCommandArgs(input: String): Array<String> = parseCommandArgs(input).toTypedArray()
@JsExport fun jsSubstituteArgs(content: String, args: dynamic): String = substituteArgs(content, strings(args))

@JsExport
fun jsExpandPromptTemplate(text: String, templates: dynamic): String =
    expandPromptTemplate(text, List(templates.length as Int) { PromptTemplate(templates[it].name, templates[it].content) })

@JsExport
fun jsParseFrontmatter(content: String): dynamic {
    val parsed = parseFrontmatter(content)
    return json("frontmatter" to JSON.parse<dynamic>(parsed.frontmatter.toString()), "body" to parsed.body)
}

@JsExport fun jsStripFrontmatter(content: String): String = stripFrontmatter(content)
