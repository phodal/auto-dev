package cc.unitmesh.autodev.coding.resources

import cc.unitmesh.autodev.coding.resources.ResourceSource.Kind
import kotlinx.serialization.json.JsonPrimitive

data class Skill(
    val name: String,
    val description: String,
    val filePath: String,
    val baseDir: String,
    val sourceInfo: SourceInfo = SourceInfo(filePath, baseDir = baseDir),
    val disableModelInvocation: Boolean = false,
)

internal class SkillScan(private val files: ResourceSource) {
    val skills = mutableListOf<Skill>()
    val diagnostics = mutableListOf<ResourceDiagnostic>()
    private val ancestors = mutableSetOf<String>()

    fun directory(path: String, source: String, prefix: String = "", inherited: List<IgnoreRule> = emptyList()) {
        val key = attempt({ path }) { files.key(path) }
        if (!ancestors.add(key)) return
        try {
            val entries = attempt({ return }) { files.list(path) }
            val rules = inherited + listOf(".gitignore", ".ignore", ".fdignore").flatMap { name ->
                if (name !in entries) emptyList() else attempt({ emptyList() }) {
                    files.read(files.resolve(path, name)).lines().mapNotNull { ignoreRule(prefix, it) }
                }
            }
            fun ignored(name: String, directory: Boolean) =
                rules.lastOrNull { it.matches(prefix + name, directory) }?.exclude == true

            if ("SKILL.md" in entries && !ignored("SKILL.md", false)) {
                val declared = files.resolve(path, "SKILL.md")
                if (attempt({ null }) { files.kind(declared) } == Kind.FILE) {
                    file(declared, source)
                    return
                }
            }
            for (name in entries) {
                if (name.startsWith('.') || name == "node_modules") continue
                val child = files.resolve(path, name)
                val kind = attempt({ null }) { files.kind(child) } ?: continue
                if (ignored(name, kind == Kind.DIRECTORY)) continue
                if (kind == Kind.DIRECTORY) directory(child, source, "$prefix$name/", rules)
                else if (kind == Kind.FILE && prefix.isEmpty() && name.endsWith(".md")) file(child, source)
            }
        } finally {
            ancestors.remove(key)
        }
    }

    fun file(path: String, source: String) {
        fun warn(message: String) { diagnostics.add(ResourceDiagnostic(path, message)) }
        val declared = path.substringAfterLast(files.separator) == "SKILL.md"
        val text = attempt({ warn(it.message ?: "failed to read skill file"); return }) { files.read(path) }
        val data = attempt({
            if (declared) warn(it.message ?: "failed to parse skill file")
            return
        }) { parseFrontmatter(text) }
        val description = data.string("description").orEmpty()
        if (!declared && description.isBlank()) return
        val dir = files.resolve(path, "..")
        val name = data.string("name").orEmpty().ifEmpty { dir.substringAfterLast(files.separator) }
        if (description.isBlank()) warn("description is required")
        else if (description.length > 1024) warn("description exceeds 1024 characters (${description.length})")
        if (name.length > 64) warn("name exceeds 64 characters (${name.length})")
        if (name.isEmpty() || name.any { it !in 'a'..'z' && it !in '0'..'9' && it != '-' }) {
            warn("name contains invalid characters (must be lowercase a-z, 0-9, hyphens only)")
        }
        if (name.startsWith('-') || name.endsWith('-')) warn("name must not start or end with a hyphen")
        if ("--" in name) warn("name must not contain consecutive hyphens")
        if (description.isBlank()) return
        val info = when (source) {
            "user", "project" -> SourceInfo(path, scope = source, baseDir = dir)
            "path" -> SourceInfo(path, baseDir = dir)
            else -> SourceInfo(path, source, baseDir = dir)
        }
        skills.add(Skill(name, description, path, dir, info, data.frontmatter["disable-model-invocation"] == JsonPrimitive(true)))
    }
}

private fun String.xml() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    .replace("\"", "&quot;").replace("'", "&apos;")

fun formatSkillsForPrompt(skills: List<Skill>, fileReadTool: String = "read"): String {
    val visible = skills.filterNot { it.disableModelInvocation }
    if (visible.isEmpty()) return ""
    return buildString {
        appendLine("\n\nThe following skills provide specialized instructions for specific tasks.")
        append(when (fileReadTool) {
            "read" -> "Use the read tool to load"
            "bash" -> "Use bash to load"
            else -> "Load"
        })
        appendLine(" a skill's file when the task matches its description.")
        appendLine("Resolve relative paths against the skill's directory (parent of SKILL.md). Use absolute paths in tool calls.")
        appendLine()
        appendLine("<available_skills>")
        for (skill in visible) {
            appendLine("  <skill>")
            appendLine("    <name>${skill.name.xml()}</name>")
            appendLine("    <description>${skill.description.xml()}</description>")
            appendLine("    <location>${skill.filePath.xml()}</location>")
            appendLine("  </skill>")
        }
        append("</available_skills>")
    }
}
