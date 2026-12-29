package cc.unitmesh.autodev.coding.resources

import kotlin.coroutines.cancellation.CancellationException

/** Read-only host capability. The host owns access checks, including symlink targets. */
interface ResourceSource {
    enum class Kind { FILE, DIRECTORY, OTHER }

    /** Return null for missing entries and broken links. */
    fun kind(path: String): Kind?
    fun list(directory: String): List<String>
    fun read(path: String): String
    fun key(path: String): String = path

    /** In-memory sources use slash paths. Native hosts can supply their own path operations. */
    val separator: Char get() = '/'
    fun resolve(base: String, path: String): String {
        val full = if (path.startsWith('/')) path else "$base/$path"
        val parts = mutableListOf<String>()
        for (part in full.split('/')) when (part) {
            "", "." -> Unit
            ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
            else -> parts.add(part)
        }
        return parts.joinToString("/", prefix = "/")
    }
}

data class SourceInfo(
    val path: String,
    val source: String = "local",
    val scope: String = "temporary",
    val origin: String = "top-level",
    val baseDir: String? = null,
    val changelogPath: String? = null,
)

data class ResourceCollision(val resourceType: String, val name: String, val winnerPath: String, val loserPath: String)
data class ResourceDiagnostic(
    val path: String,
    val message: String,
    val collision: ResourceCollision? = null,
) {
    val type: String get() = if (collision == null) "warning" else "collision"
}

data class LoadSkillsResult(val skills: List<Skill>, val diagnostics: List<ResourceDiagnostic>)
data class LoadPromptTemplatesResult(val templates: List<PromptTemplate>, val diagnostics: List<ResourceDiagnostic>)

internal inline fun <T> attempt(onError: (Exception) -> T, action: () -> T): T = try {
    action()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    onError(e)
}

/** One loader per workspace. Each load takes a fresh snapshot, with no implicit home directory. */
class ResourceLoader(
    private val files: ResourceSource,
    cwd: String,
    agentDir: String? = null,
    private val homeDir: String? = null,
    private val configDir: String = ".pi",
) {
    private fun resolve(base: String, path: String): String {
        val home = homeDir
        return if (home != null && (path == "~" || path.startsWith("~/") || path.startsWith("~${files.separator}"))) {
            files.resolve(home, path.drop(2).trimStart('/', files.separator))
        } else files.resolve(base, path)
    }

    private val project = resolve(".", cwd)
    private val global = agentDir?.let { resolve(".", it) }

    private fun visit(
        folder: String,
        paths: List<String>,
        defaults: Boolean,
        diagnostics: MutableList<ResourceDiagnostic>,
        load: (String, Boolean, String, String?) -> Unit,
    ) {
        val user = global?.let { files.resolve(it, folder) }
        val local = files.resolve(files.resolve(project, configDir), folder)
        fun rootFor(path: String) = listOfNotNull(user, local).firstOrNull {
            path == it || path.startsWith(it + files.separator)
        }

        fun entry(path: String, defaultScope: String? = null) {
            attempt<Unit>({ e -> diagnostics.add(ResourceDiagnostic(path, e.message ?: "failed to read $folder path")) }) {
                val kind = files.kind(path)
                val directory = kind == ResourceSource.Kind.DIRECTORY
                if (defaultScope != null && !directory) return
                if (!directory && (kind != ResourceSource.Kind.FILE || !path.endsWith(".md"))) {
                    if (folder == "skills") {
                        val reason = if (kind == null) "does not exist" else "is not a markdown file"
                        diagnostics.add(ResourceDiagnostic(path, "skill path $reason"))
                    }
                    return
                }
                // With defaults enabled Pi marks additional skill paths as temporary.
                val root = if (folder == "skills" && defaults && defaultScope == null) null else rootFor(path)
                val scope = defaultScope ?: when (root) {
                    null -> "temporary"
                    user -> "user"
                    else -> "project"
                }
                load(path, directory, scope, root)
            }
        }
        if (defaults) {
            if (user != null) entry(user, "user")
            entry(local, "project")
        }
        paths.forEach { entry(resolve(project, it.trim())) }
    }

    fun loadSkillsFromDir(dir: String, source: String = "path"): LoadSkillsResult {
        val scan = SkillScan(files)
        scan.directory(resolve(project, dir), source)
        return LoadSkillsResult(scan.skills, scan.diagnostics)
    }

    fun loadSkills(skillPaths: List<String> = emptyList(), includeDefaults: Boolean = true): LoadSkillsResult {
        val scan = SkillScan(files)
        visit("skills", skillPaths, includeDefaults, scan.diagnostics) { path, directory, scope, _ ->
            val source = if (scope == "temporary") "path" else scope
            if (directory) scan.directory(path, source) else scan.file(path, source)
        }
        val winners = linkedMapOf<String, Skill>()
        val seen = mutableSetOf<String>()
        for (skill in scan.skills) {
            val key = attempt({ skill.filePath }) { files.key(skill.filePath) }
            if (key in seen) continue
            val name = skill.name
            val winner = winners[name]
            if (winner == null) {
                seen.add(key)
                winners[name] = skill
            } else {
                val collision = ResourceCollision("skill", name, winner.filePath, skill.filePath)
                scan.diagnostics.add(ResourceDiagnostic(skill.filePath, "name \"$name\" collision", collision))
            }
        }
        return LoadSkillsResult(winners.values.toList(), scan.diagnostics)
    }

    /** Match the discovery snapshot, but read the current body through the same scoped source. */
    fun expandSkillCommand(text: String, skills: List<Skill>): String {
        val command = parseSkillCommand(text) ?: return text
        // Skills hidden from the system prompt remain available for explicit invocation.
        val skill = skills.firstOrNull { it.name == command.name } ?: return text
        return attempt({ text }) {
            command.expand(skill.filePath, skill.baseDir, files.read(skill.filePath))
        }
    }

    fun loadPromptTemplates(
        promptPaths: List<String> = emptyList(),
        includeDefaults: Boolean = true,
    ): LoadPromptTemplatesResult {
        val templates = mutableListOf<PromptTemplate>()
        val diagnostics = mutableListOf<ResourceDiagnostic>()
        visit("prompts", promptPaths, includeDefaults, diagnostics) { path, directory, scope, root ->
            val candidates = if (directory) {
                files.list(path).filter { it.endsWith(".md") }.map { files.resolve(path, it) }
            } else listOf(path)
            for (file in candidates) {
                attempt<Unit>({ e -> diagnostics.add(ResourceDiagnostic(file, e.message ?: "failed to load prompt template")) }) {
                    if (directory && files.kind(file) != ResourceSource.Kind.FILE) return@attempt
                    val data = parseFrontmatter(files.read(file))
                    val description = data.string("description").orEmpty().ifEmpty {
                        val line = data.body.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
                        if (line.length > 60) line.take(60) + "..." else line
                    }
                    templates.add(PromptTemplate(
                        name = file.substringAfterLast(files.separator).removeSuffix(".md"),
                        content = data.body,
                        description = description,
                        argumentHint = data.string("argument-hint")?.takeIf { it.isNotEmpty() },
                        filePath = file,
                        sourceInfo = SourceInfo(file, scope = scope, baseDir = root ?: files.resolve(file, "..")),
                    ))
                }
            }
        }
        return LoadPromptTemplatesResult(templates, diagnostics)
    }
}
