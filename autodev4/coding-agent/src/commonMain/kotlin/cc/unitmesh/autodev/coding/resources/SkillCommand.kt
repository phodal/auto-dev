package cc.unitmesh.autodev.coding.resources

internal class SkillCommand(val name: String, private val args: String) {
    fun expand(filePath: String, baseDir: String, content: String): String = buildString {
        appendLine("<skill name=\"$name\" location=\"$filePath\">")
        appendLine("References are relative to $baseDir.")
        appendLine()
        appendLine(stripFrontmatter(content).trim())
        append("</skill>")
        if (args.isNotEmpty()) append("\n\n$args")
    }
}

internal fun parseSkillCommand(text: String): SkillCommand? {
    if (!text.startsWith("/skill:")) return null
    // Pi splits on a literal space and keeps the remaining argument text intact.
    val name = text.substringBefore(' ').removePrefix("/skill:")
    return SkillCommand(name, text.substringAfter(' ', "").trim())
}
